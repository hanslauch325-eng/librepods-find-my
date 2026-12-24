// GPL-3.0 – Native ColorOS 17 styled Compose UI for Stufe 3 LibrePods feature screens.
package me.kavishdevar.librepods.presentation.activities

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.launch
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.presentation.screens.apple.HeadOrientationView
import me.kavishdevar.librepods.presentation.screens.apple.NO_HEAD_POSE
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.core.privileged.HeadPoseTelemetry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val FeatTeal = Color(0xFF00A2C7)
private val FeatDarkBg = Color(0xFF0D0D0F)
private val FeatLightBg = Color(0xFFF5F5F7)

@Composable
private fun ColorOsFeatureScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    val isDark = isSystemInDarkTheme()
    val bgColor = if (isDark) FeatDarkBg else FeatLightBg
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val scrollState = rememberScrollState()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
    ) {
        ColorOsBounceScrollColumn(
            scrollState = scrollState,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .padding(top = statusTop + 68.dp, bottom = navBottom + 28.dp)
        ) {
            Text(
                text = title,
                fontSize = 30.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }

        // Top scroll scrim
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(statusTop + 72.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(bgColor, bgColor.copy(alpha = 0.85f), Color.Transparent)
                    )
                )
        )

        // Pinned ColorOS 17 glass circular Back button
        Box(
            modifier = Modifier
                .padding(top = statusTop + 10.dp, start = 16.dp)
        ) {
            ColorOsGlassBackButton(isDark = isDark, onClick = onBack)
        }
    }
}

@Composable
internal fun ColorOsEqualizerScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val customEq = uiState.state.customEq
    val enabled = customEq.isEnabled()
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    var low by remember(customEq.low) { mutableFloatStateOf(customEq.low.toFloat()) }
    var mid by remember(customEq.mid) { mutableFloatStateOf(customEq.mid.toFloat()) }
    var high by remember(customEq.high) { mutableFloatStateOf(customEq.high.toFloat()) }

    ColorOsFeatureScaffold(title = stringResource(R.string.equalizer), onBack = onBack) {
        SectionHeader(loc("Mode", "Modus"))
        ColorOsCard {
            ColorOsRadioRow(
                title = stringResource(R.string.recommended),
                selected = !enabled,
                enabled = true,
                onClick = { viewModel.setCustomEqEnabled(false) }
            )
            SubpageDivider()
            ColorOsRadioRow(
                title = stringResource(R.string.custom),
                selected = enabled,
                enabled = true,
                onClick = { viewModel.setCustomEqEnabled(true) }
            )
        }

        if (enabled) {
            Spacer(modifier = Modifier.height(16.dp))
            SectionHeader(loc("Presets", "Voreinstellungen"))
            ColorOsCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        Triple(loc("Flat", "Neutral"), Triple(50, 50, 50), 0),
                        Triple(loc("Bass", "Bass"), Triple(80, 50, 45), 1),
                        Triple(loc("Vocal", "Stimme"), Triple(40, 75, 55), 2),
                        Triple(loc("Treble", "Höhen"), Triple(45, 55, 80), 3)
                    ).forEach { (label, vals, _) ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(FeatTeal.copy(alpha = 0.16f))
                                .clickable {
                                    low = vals.first.toFloat()
                                    mid = vals.second.toFloat()
                                    high = vals.third.toFloat()
                                    viewModel.setCustomEq(vals.first, vals.second, vals.third)
                                }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = FeatTeal
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            SectionHeader(loc("3-Band Equalizer", "3-Band-Equalizer"))
            ColorOsCard {
                ColorOsEqCurveCanvas(
                    low = low,
                    mid = mid,
                    high = high,
                    lowLabel = loc("Bass", "Bass"),
                    midLabel = loc("Mid", "Mitten"),
                    highLabel = loc("Treble", "Höhen"),
                    onChanged = { l, m, h ->
                        low = l
                        mid = m
                        high = h
                    },
                    onCommit = {
                        viewModel.setCustomEq(low.roundToInt(), mid.roundToInt(), high.roundToInt())
                    }
                )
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
    onChanged: (Float, Float, Float) -> Unit,
    onCommit: () -> Unit
) {
    val isDark = isSystemInDarkTheme()
    var activeBand by remember { mutableIntStateOf(-1) }
    val curLow by androidx.compose.runtime.rememberUpdatedState(low)
    val curMid by androidx.compose.runtime.rememberUpdatedState(mid)
    val curHigh by androidx.compose.runtime.rememberUpdatedState(high)

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = false,
                            pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial
                        )
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val padX = w * 0.14f
                        val padTop = 18.dp.toPx()
                        val padBot = 18.dp.toPx()
                        val xs = floatArrayOf(padX, w * 0.5f, w - padX)
                        val band = xs.indices.minByOrNull { kotlin.math.abs(down.position.x - xs[it]) } ?: 1
                        activeBand = band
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
                            onChanged(lVal, mVal, hVal)
                        }
                        updateY(down.position.y)
                        down.consume()
                        try {
                            while (true) {
                                val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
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
                            onCommit()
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
            val gridColor = if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.08f)

            // Horizontal guide lines (0%, 50%, 100%)
            for (frac in listOf(0f, 0.5f, 1f)) {
                val gy = padTop + usableH * frac
                drawLine(gridColor, Offset(0f, gy), Offset(w, gy), strokeWidth = 1.dp.toPx())
            }

            val pts = listOf(
                Offset(padX, padTop + usableH * (1f - low / 100f)),
                Offset(w * 0.5f, padTop + usableH * (1f - mid / 100f)),
                Offset(w - padX, padTop + usableH * (1f - high / 100f))
            )

            // Smooth cubic curve across the 3 EQ bands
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
                    colors = listOf(FeatTeal.copy(alpha = 0.28f), Color.Transparent),
                    startY = padTop,
                    endY = h
                )
            )
            drawPath(
                path = curve,
                color = FeatTeal,
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            )

            // Draggable control nodes
            pts.forEachIndexed { idx, pt ->
                val active = activeBand == idx
                drawCircle(
                    color = FeatTeal.copy(alpha = if (active) 0.32f else 0.18f),
                    radius = if (active) 17.dp.toPx() else 12.dp.toPx(),
                    center = pt
                )
                drawCircle(color = FeatTeal, radius = 8.dp.toPx(), center = pt)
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
                    Text(lbl, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(pct, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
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
    var measuring by remember { mutableStateOf(current != null) }
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    ColorOsFeatureScaffold(title = loc("Heart Rate", "Herzfrequenz"), onBack = onBack) {
        ColorOsCard {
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
                        .background(Color(0xFFFF3B30).copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = null,
                        tint = Color(0xFFFF3B30),
                        modifier = Modifier.size(28.dp)
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = current?.bpm?.let { "$it BPM" } ?: "-- BPM",
                    fontSize = 36.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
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
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                // Always-visible ColorOS 17 Live BPM Chart
                ColorOsHeartRateChart(
                    samples = samples,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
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
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = FeatTeal),
                    contentPadding = PaddingValues(horizontal = 28.dp, vertical = 12.dp)
                ) {
                    Text(
                        text = if (measuring) loc("Stop Measurement", "Messung stoppen")
                        else loc("Start Measurement", "Messung starten"),
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(loc("Settings", "Einstellungen"))
        ColorOsCard {
            ColorOsToggleRow(
                title = loc("Start automatically", "Automatisch starten"),
                subtitle = loc(
                    "Automatically start heart rate measurement when wearing AirPods.",
                    "Startet die Herzfrequenzmessung automatisch beim Tragen der AirPods."
                ),
                checked = uiState.settings.hrmAutoStart,
                enabled = true,
                isDark = isSystemInDarkTheme(),
                onCheckedChange = { checked ->
                    viewModel.updateSettings { it.copy(hrmAutoStart = checked) }
                }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(loc("Workout", "Workout"))
        ColorOsCard {
            ColorOsNavRow(
                title = loc("Start Workout Session", "Workout-Sitzung starten"),
                onClick = onOpenWorkout
            )
        }
    }
}

@Composable
private fun ColorOsHeartRateChart(
    samples: List<HeartRateSample>,
    modifier: Modifier = Modifier
) {
    val lineColor = Color(0xFFFF3B30)
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val padY = 12.dp.toPx()
        val spanY = (h - padY * 2).coerceAtLeast(1f)
        for (f in floatArrayOf(0f, 0.5f, 1f)) {
            val y = padY + f * spanY
            drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
        }
        val pts = samples.takeLast(60)
        if (pts.size < 2) {
            if (pts.size == 1) {
                drawCircle(lineColor, radius = 5.dp.toPx(), center = Offset(w / 2f, h / 2f))
            }
            return@Canvas
        }
        val minBpm = (pts.minOf { it.bpm } - 5).coerceAtLeast(30)
        val maxBpm = (pts.maxOf { it.bpm } + 5).coerceAtLeast(minBpm + 10)
        val path = Path()
        val fill = Path()
        pts.forEachIndexed { idx, s ->
            val x = idx.toFloat() / (pts.size - 1) * w
            val norm = (s.bpm - minBpm).toFloat() / (maxBpm - minBpm)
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
                drawCircle(lineColor, radius = 4.5.dp.toPx(), center = Offset(x, y))
                drawCircle(Color.White, radius = 2.dp.toPx(), center = Offset(x, y))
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
    val isDark = isSystemInDarkTheme()
    val aidStatus = state.controlStates[ControlCommandIdentifier.HEARING_AID]
    val assistStatus = state.controlStates[ControlCommandIdentifier.HEARING_ASSIST_CONFIG]
    var enabled by remember(aidStatus, assistStatus) {
        mutableStateOf((aidStatus?.getOrNull(1) == 0x01.toByte()) && (assistStatus?.getOrNull(0) == 0x01.toByte()))
    }
    var showConfirm by remember { mutableStateOf(false) }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(stringResource(R.string.hearing_aid)) },
            text = { Text(stringResource(R.string.hearing_aid_description)) },
            confirmButton = {
                TextButton(onClick = {
                    showConfirm = false
                    enabled = true
                    viewModel.setControlCommand(ControlCommandIdentifier.HEARING_AID, byteArrayOf(0x01, 0x01))
                    viewModel.setControlCommand(ControlCommandIdentifier.HEARING_ASSIST_CONFIG, 0x01.toByte())
                }) {
                    Text(stringResource(android.R.string.ok), color = FeatTeal)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    ColorOsFeatureScaffold(title = stringResource(R.string.hearing_aid), onBack = onBack) {
        ColorOsCard {
            ColorOsToggleRow(
                title = stringResource(R.string.hearing_aid),
                subtitle = stringResource(R.string.hearing_aid_description),
                checked = enabled,
                enabled = true,
                isDark = isDark,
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
            SubpageDivider()
            ColorOsNavRow(
                title = stringResource(R.string.adjustments),
                onClick = onOpenAdjustments
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
        ColorOsCard {
            ColorOsNavRow(
                title = stringResource(R.string.update_hearing_test),
                onClick = onOpenHearingTest
            )
        }
    }
}

@Composable
internal fun ColorOsHeadTrackingScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsState()
    // Active collector enables HeadPoseTelemetry publication in AACPManager
    val latestPose by HeadPoseTelemetry.latest.collectAsState()
    val isDark = isSystemInDarkTheme()
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val settingsPrefs = remember(ctx) {
        ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
    }
    val headGesturesOn = uiState.settings.headGesturesEnabled
    val primaryRight = uiState.state.primaryComponent == me.kavishdevar.librepods.core.devices.DeviceComponent.RIGHT
    val mirrorKey = if (primaryRight) {
        me.kavishdevar.librepods.services.SpatialHeadTrackingController.MIRROR_EAR_RIGHT_PREF_KEY
    } else {
        me.kavishdevar.librepods.services.SpatialHeadTrackingController.MIRROR_EAR_LEFT_PREF_KEY
    }
    var flipPitchRoll by remember(mirrorKey) {
        mutableStateOf(settingsPrefs.getBoolean(mirrorKey, false))
    }
    var autoRecenter by remember {
        mutableStateOf(
            settingsPrefs.getBoolean(
                me.kavishdevar.librepods.services.SpatialHeadTrackingController.APPLE_RECENTER_PREF_KEY,
                false
            )
        )
    }
    var gestureStatus by remember { mutableStateOf("") }
    var recenteredFeedback by remember { mutableStateOf(false) }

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
    LaunchedEffect(recenteredFeedback) {
        if (recenteredFeedback) {
            delay(1_800)
            recenteredFeedback = false
        }
    }

    ColorOsFeatureScaffold(title = loc("Head Gestures", "Kopfgesten"), onBack = onBack) {
        // Live 3D Head Orientation Card (ColorOS 17 styled)
        ColorOsCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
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
                        .height(220.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(loc("Head Gestures", "Kopfgesten"))
        ColorOsCard {
            ColorOsToggleRow(
                title = loc("Head Gestures", "Kopfgesten"),
                subtitle = loc(
                    "Nod your head yes or shake your head no to respond to calls and announcements.",
                    "Nicke oder schüttle den Kopf, um auf Anrufe und Ansagen zu reagieren."
                ),
                checked = headGesturesOn,
                enabled = true,
                isDark = isDark,
                onCheckedChange = { viewModel.setHeadGesturesEnabled(it) }
            )
            SubpageDivider()
            ColorOsToggleRow(
                title = loc("Automatically recenter after 5 seconds", "Nach 5 Sekunden automatisch zentrieren"),
                subtitle = loc(
                    "Recenters head orientation when your head stays still for 5 seconds.",
                    "Zentriert die Kopfausrichtung, wenn der Kopf 5 Sekunden ruhig bleibt."
                ),
                checked = autoRecenter,
                enabled = true,
                isDark = isDark,
                onCheckedChange = { checked ->
                    autoRecenter = checked
                    settingsPrefs.edit()
                        .putBoolean(
                            me.kavishdevar.librepods.services.SpatialHeadTrackingController.APPLE_RECENTER_PREF_KEY,
                            checked
                        )
                        .apply()
                }
            )
            SubpageDivider()
            ColorOsToggleRow(
                title = loc("Flip Pitch / Roll (Invert)", "Neigung / Rollen umkehren"),
                subtitle = loc(
                    "Inverts pitch and roll axes for the active primary AirPod.",
                    "Kehrt Neigungs- und Rollachse für den aktiven primären AirPod um."
                ),
                checked = flipPitchRoll,
                enabled = true,
                isDark = isDark,
                onCheckedChange = { checked ->
                    flipPitchRoll = checked
                    settingsPrefs.edit().putBoolean(mirrorKey, checked).apply()
                }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(loc("Calibration & Test", "Kalibrierung & Test"))
        ColorOsCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            viewModel.recenterHeadPose()
                            recenteredFeedback = true
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(23.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FeatTeal)
                    ) {
                        Text(
                            if (recenteredFeedback) loc("Recentered", "Zentriert")
                            else loc("Recenter now", "Jetzt zentrieren"),
                            color = Color.White
                        )
                    }
                    Button(
                        onClick = {
                            gestureStatus = loc("Nod or shake your head…", "Nicke oder schüttle den Kopf…")
                            scope.launch {
                                viewModel.detectHeadGestures { yes ->
                                    gestureStatus = if (yes) {
                                        loc("\"Yes\" gesture detected", "„Ja“-Geste erkannt")
                                    } else {
                                        loc("\"No\" gesture detected", "„Nein“-Geste erkannt")
                                    }
                                }
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(23.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FeatTeal.copy(alpha = 0.16f),
                            contentColor = FeatTeal
                        )
                    ) {
                        Text(loc("Test Gestures", "Gesten testen"))
                    }
                }
                if (gestureStatus.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = gestureStatus,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = FeatTeal
                    )
                }
            }
        }
    }
}

@Composable
internal fun ColorOsRecorderScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val isRecording = uiState.state.recordingState.isRecording
    val recordings = uiState.recordings
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    var elapsedSec by remember { mutableIntStateOf(0) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    var mediaPlayer by remember { mutableStateOf<android.media.MediaPlayer?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { mediaPlayer?.stop(); mediaPlayer?.release() }
            mediaPlayer = null
        }
    }

    LaunchedEffect(Unit) { viewModel.refreshRecordings() }
    LaunchedEffect(isRecording) {
        if (isRecording) {
            elapsedSec = 0
            while (true) {
                delay(1_000)
                elapsedSec++
            }
        } else {
            delay(1_200)
            viewModel.refreshRecordings()
        }
    }

    val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    ColorOsFeatureScaffold(title = loc("Recorder", "Aufnahme"), onBack = onBack) {
        ColorOsCard {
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
                    color = if (isRecording) Color(0xFFFF3B30) else MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(16.dp))
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(
                            if (isRecording) Color(0xFFFF3B30)
                            else FeatTeal
                        )
                        .clickable {
                            if (isRecording) viewModel.stopRecording() else viewModel.startRecording()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isRecording) Icons.Rounded.Close else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = if (isRecording) loc("Recording with AirPods…", "Aufnahme über AirPods…")
                    else loc("Tap to record audio", "Tippen zum Aufnehmen"),
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(loc("Saved Recordings", "Gespeicherte Aufnahmen"))
        ColorOsCard {
            if (recordings.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = loc("No recordings yet", "Noch keine Aufnahmen"),
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                var menuRec by remember { mutableStateOf<me.kavishdevar.librepods.core.data.recording.Recording?>(null) }
                var renameRec by remember { mutableStateOf<me.kavishdevar.librepods.core.data.recording.Recording?>(null) }
                var renameInput by remember { mutableStateOf("") }

                if (renameRec != null) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { renameRec = null },
                        title = { Text(loc("Rename recording", "Aufnahme umbenennen")) },
                        text = {
                            androidx.compose.material3.OutlinedTextField(
                                value = renameInput,
                                onValueChange = { renameInput = it },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = {
                                val target = renameRec
                                val clean = renameInput.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
                                if (target != null && clean.isNotEmpty()) {
                                    val dest = java.io.File(target.file.parentFile, "$clean.wav")
                                    if (!dest.exists()) {
                                        runCatching { target.file.renameTo(dest) }
                                        viewModel.refreshRecordings()
                                    }
                                }
                                renameRec = null
                            }) {
                                Text(stringResource(android.R.string.ok))
                            }
                        },
                        dismissButton = {
                            androidx.compose.material3.TextButton(onClick = { renameRec = null }) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        }
                    )
                }

                recordings.forEachIndexed { idx, rec ->
                    if (idx > 0) SubpageDivider()
                    val isThisPlaying = playingPath == rec.file.absolutePath
                    val rowInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    val rowPressed by rowInteraction.collectIsPressedAsState()
                    val rowScale by androidx.compose.animation.core.animateFloatAsState(
                        targetValue = if (rowPressed || menuRec == rec) 0.96f else 1f,
                        animationSpec = androidx.compose.animation.core.spring(
                            dampingRatio = 0.58f,
                            stiffness = 380f
                        ),
                        label = "recRowBounce"
                    )
                    val view = androidx.compose.ui.platform.LocalView.current
                    Box {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    scaleX = rowScale
                                    scaleY = rowScale
                                }
                                .combinedClickable(
                                    interactionSource = rowInteraction,
                                    indication = null,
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
                                                val mp = android.media.MediaPlayer().apply {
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
                                        view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                                        menuRec = rec
                                    }
                                )
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(FeatTeal.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isThisPlaying) Icons.Rounded.Close else Icons.Rounded.PlayArrow,
                                    contentDescription = null,
                                    tint = FeatTeal,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = rec.file.nameWithoutExtension,
                                    fontSize = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = dateFmt.format(Date(rec.file.lastModified())),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // Native-styled ColorOS 17 Floating Popup Menu with Spring Bounce + GPU AGSL Contour Glow
                        if (menuRec == rec) {
                            androidx.compose.ui.window.Popup(
                                alignment = Alignment.TopEnd,
                                onDismissRequest = { menuRec = null },
                                properties = androidx.compose.ui.window.PopupProperties(focusable = true)
                            ) {
                                val menuScale = remember { androidx.compose.animation.core.Animatable(0.80f) }
                                val menuAlpha = remember { androidx.compose.animation.core.Animatable(0f) }
                                LaunchedEffect(Unit) {
                                    launch {
                                        menuScale.animateTo(
                                            1f,
                                            androidx.compose.animation.core.spring(
                                                dampingRatio = 0.60f,
                                                stiffness = 420f
                                            )
                                        )
                                    }
                                    launch {
                                        menuAlpha.animateTo(1f, androidx.compose.animation.core.tween(130))
                                    }
                                }
                                val darkMenu = isSystemInDarkTheme()
                                Surface(
                                    modifier = Modifier
                                        .padding(end = 16.dp, top = 6.dp)
                                        .width(196.dp)
                                        .graphicsLayer {
                                            scaleX = menuScale.value
                                            scaleY = menuScale.value
                                            alpha = menuAlpha.value
                                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.9f, 0.1f)
                                        }
                                        .clip(RoundedCornerShape(20.dp))
                                        .colorOsContourGlow(
                                            cornerRadius = 20.dp,
                                            isDark = darkMenu,
                                            ambientBorderAlpha = 0.20f,
                                            glowColor = if (darkMenu) Color(0xFFE8F6FA) else FeatTeal
                                        ),
                                    shape = RoundedCornerShape(20.dp),
                                    color = if (darkMenu) Color(0xFF26262A) else Color.White,
                                    shadowElevation = 20.dp
                                ) {
                                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                        ColorOsPopupMenuRow(
                                            label = loc("Rename", "Umbenennen"),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            onClick = {
                                                menuRec = null
                                                renameInput = rec.file.nameWithoutExtension
                                                renameRec = rec
                                            }
                                        )
                                        SubpageDivider()
                                        ColorOsPopupMenuRow(
                                            label = loc("Share", "Teilen"),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            onClick = {
                                                menuRec = null
                                                runCatching {
                                                    val uri = androidx.core.content.FileProvider.getUriForFile(
                                                        ctx,
                                                        "${ctx.packageName}.fileprovider",
                                                        rec.file
                                                    )
                                                    val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                                        type = "audio/wav"
                                                        putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    ctx.startActivity(android.content.Intent.createChooser(share, null))
                                                }
                                            }
                                        )
                                        SubpageDivider()
                                        ColorOsPopupMenuRow(
                                            label = loc("Delete", "Löschen"),
                                            color = Color(0xFFFF4D4F),
                                            onClick = {
                                                menuRec = null
                                                if (isThisPlaying) {
                                                    runCatching { mediaPlayer?.stop(); mediaPlayer?.release() }
                                                    mediaPlayer = null
                                                    playingPath = null
                                                }
                                                viewModel.deleteRecording(rec)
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

@Composable
private fun ColorOsPopupMenuRow(
    label: String,
    color: Color,
    onClick: () -> Unit
) {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.62f, stiffness = 420f),
        label = "menuItemBounce"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = color
        )
    }
}

@Composable
internal fun ColorOsWorkoutScreen(
    app: me.kavishdevar.librepods.LibrePodsApplication,
    onBack: () -> Unit
) {
    val workoutState by app.workoutManager.state.collectAsState()
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val sec = workoutState.measuredSeconds.toLong()
    val timeText = String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)

    ColorOsFeatureScaffold(title = loc("Workout", "Workout"), onBack = onBack) {
        ColorOsCard {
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
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = timeText,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    color = FeatTeal
                )
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!workoutState.active) {
                        Button(
                            onClick = { app.workoutManager.start() },
                            shape = RoundedCornerShape(24.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FeatTeal),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Text(loc("Start", "Starten"), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    } else {
                        Button(
                            onClick = {
                                if (workoutState.paused) app.workoutManager.resume()
                                else app.workoutManager.pause()
                            },
                            shape = RoundedCornerShape(24.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isSystemInDarkTheme()) Color(0xFF3A3A3E) else Color(0xFFE5E6EA)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Text(
                                text = if (workoutState.paused) loc("Resume", "Fortsetzen") else loc("Pause", "Pause"),
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Button(
                            onClick = { app.workoutManager.stop() },
                            shape = RoundedCornerShape(24.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF4D4F)),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Text(loc("Stop", "Beenden"), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(loc("Heart Rate Zones", "Herzfrequenzzonen"))
        ColorOsCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val totalSec = workoutState.zoneCounts.sum().coerceAtLeast(1)
                me.kavishdevar.librepods.workout.HeartRateZone.entries.forEachIndexed { idx, zone ->
                    val zSec = workoutState.zoneCounts.getOrElse(idx) { 0 }
                    val frac = (zSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${zone.label} BPM",
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = String.format(Locale.US, "%02d:%02d", zSec / 60, zSec % 60),
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.height(5.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (isSystemInDarkTheme()) Color(0xFF2C2C30) else Color(0xFFE5E6EA))
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fraction = frac.coerceAtLeast(if (zSec > 0) 0.04f else 0f))
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(FeatTeal)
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
    device: me.kavishdevar.librepods.core.devices.AppleDevice,
    onBack: () -> Unit
) {
    val state by device.state.collectAsState()
    val connState by device.connectionState.collectAsState()
    val isConnected = connState == me.kavishdevar.librepods.core.devices.ConnectionState.CONNECTED
    val isDark = isSystemInDarkTheme()
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val parsed = remember(state.transparencyData) {
        me.kavishdevar.librepods.core.bluetooth.att.types
            .parseTransparencySettingsResponse(state.transparencyData)
    }

    var enabled by remember(parsed?.enabled) { mutableStateOf(parsed?.enabled == true) }
    var amp by remember(parsed?.netAmplification) {
        mutableFloatStateOf(((parsed?.netAmplification ?: 0.5f) * 100f).coerceIn(-100f, 100f))
    }
    var balance by remember(parsed?.balance) {
        mutableFloatStateOf(((parsed?.balance ?: 0f) * 100f).coerceIn(-100f, 100f))
    }
    var tone by remember(parsed?.leftTone) {
        mutableFloatStateOf(((parsed?.leftTone ?: 0f) * 100f).coerceIn(-100f, 100f))
    }
    var anr by remember(parsed?.leftAmbientNoiseReduction) {
        mutableFloatStateOf(((parsed?.leftAmbientNoiseReduction ?: 0f) * 100f).coerceIn(0f, 100f))
    }
    var boost by remember(parsed?.leftConversationBoost) {
        mutableStateOf(parsed?.leftConversationBoost == true)
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    fun commit() {
        val ampF = amp / 100f
        val balF = balance / 100f
        val toneF = tone / 100f
        val anrF = anr / 100f
        val eqArr = parsed?.leftEQ ?: FloatArray(8)
        val updated = me.kavishdevar.librepods.core.bluetooth.att.types.TransparencySettings(
            enabled = enabled,
            leftEQ = eqArr,
            rightEQ = eqArr,
            leftAmplification = ampF + if (balF < 0f) -balF else 0f,
            rightAmplification = ampF + if (balF > 0f) balF else 0f,
            leftTone = toneF,
            rightTone = toneF,
            leftConversationBoost = boost,
            rightConversationBoost = boost,
            leftAmbientNoiseReduction = anrF,
            rightAmbientNoiseReduction = anrF,
            netAmplification = ampF,
            balance = balF
        )
        me.kavishdevar.librepods.core.bluetooth.att.types.sendTransparencySettings(
            writer = { handle, bytes ->
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    device.writeATTCharacteristic(handle, bytes)
                }
            },
            transparencySettings = updated
        )
    }

    ColorOsFeatureScaffold(
        title = loc("Customize Transparency Mode", "Transparenzmodus anpassen"),
        onBack = onBack
    ) {
        ColorOsCard {
            ColorOsToggleRow(
                title = loc("Custom Transparency Mode", "Benutzerdefinierter Transparenzmodus"),
                subtitle = loc(
                    "Adjust amplification, balance, tone and ambient noise reduction.",
                    "Verstärkung, Balance, Klang und Umgebungsgeräuschreduzierung anpassen."
                ),
                checked = enabled,
                enabled = isConnected,
                isDark = isDark,
                onCheckedChange = {
                    enabled = it
                    commit()
                }
            )
            SubpageDivider()
            ColorOsToggleRow(
                title = loc("Conversation Boost", "Konversationsverstärkung"),
                subtitle = loc(
                    "Focus on the voice of the person speaking in front of you.",
                    "Fokussiert auf die Stimme der Person direkt vor dir."
                ),
                checked = boost,
                enabled = isConnected && enabled,
                isDark = isDark,
                onCheckedChange = {
                    boost = it
                    commit()
                }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(loc("Sound Adjustments", "Klanganpassungen"))
        ColorOsCard {
            Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                TransparencySliderItem(
                    label = loc("Amplification", "Verstärkung"),
                    valueText = "${amp.roundToInt()}%",
                    value = amp,
                    range = -100f..100f,
                    enabled = isConnected && enabled,
                    isDark = isDark,
                    snapFraction = 0.5f,
                    onValueChange = { amp = it },
                    onCommit = { commit() }
                )
                Spacer(modifier = Modifier.height(12.dp))
                TransparencySliderItem(
                    label = loc("Balance", "Balance"),
                    valueText = "${balance.roundToInt()}%",
                    value = balance,
                    range = -100f..100f,
                    enabled = isConnected && enabled,
                    isDark = isDark,
                    snapFraction = 0.5f,
                    onValueChange = { balance = it },
                    onCommit = { commit() }
                )
                Spacer(modifier = Modifier.height(12.dp))
                TransparencySliderItem(
                    label = loc("Tone", "Klangfarbe"),
                    valueText = "${tone.roundToInt()}%",
                    value = tone,
                    range = -100f..100f,
                    enabled = isConnected && enabled,
                    isDark = isDark,
                    snapFraction = 0.5f,
                    onValueChange = { tone = it },
                    onCommit = { commit() }
                )
                Spacer(modifier = Modifier.height(12.dp))
                TransparencySliderItem(
                    label = loc("Ambient Noise Reduction", "Umgebungsgeräuschreduzierung"),
                    valueText = "${anr.roundToInt()}%",
                    value = anr,
                    range = 0f..100f,
                    enabled = isConnected && enabled,
                    isDark = isDark,
                    snapFraction = null,
                    onValueChange = { anr = it },
                    onCommit = { commit() }
                )
            }
        }
    }
}

@Composable
private fun TransparencySliderItem(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    isDark: Boolean,
    snapFraction: Float?,
    onValueChange: (Float) -> Unit,
    onCommit: () -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
            )
            Text(
                text = valueText,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f)
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        ColorOs17PillSlider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onCommit,
            valueRange = range,
            enabled = enabled,
            isDark = isDark,
            accentColor = FeatTeal,
            tickFractions = listOf(0f, 0.5f, 1f),
            snapFraction = snapFraction
        )
    }
}
