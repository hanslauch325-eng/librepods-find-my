package me.kavishdevar.librepods.presentation.screens.apple

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import kotlinx.coroutines.flow.debounce
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.presentation.components.primitives.StyledIconButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledSlider
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun HeartRateRoute(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?,
    navigateToWorkout: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()

    HeartRateScreen(
        uiState = uiState,
        navigateBack = navigateBack,
        startHr = viewModel::startHr,
        stopHr = viewModel::stopHr,
        setHrRange = viewModel::setHrRange,
        updateSettings = viewModel::updateSettings,
        navigateToWorkout = navigateToWorkout
    )
}

@Composable
fun HeartRateScreen(
    uiState: AppleUiState,
    navigateBack: (() -> Unit)?,
    startHr: () -> Unit,
    stopHr: () -> Unit,
    setHrRange: (ClosedRange<Long>) -> Unit,
    updateSettings: (transform: (AppleSettings) -> AppleSettings) -> Unit,
    navigateToWorkout: () -> Unit = {},
) {
    val design = LocalDesign.current

    val state = uiState.state
    val settings = uiState.settings

    val scrollState = rememberScrollState()

    StyledScaffold(
        title = stringResource(R.string.heart_rate),
        navigateBack = navigateBack,
        actionButtons = listOf(
            { hazeInput ->
                val icon = when (state.hrmState) {
                    BuddyState.INACTIVE -> LocalIcons.current.Play
                    BuddyState.WAITING -> LocalIcons.current.Circle
                    BuddyState.ACTIVE -> LocalIcons.current.Pause
                }
                if (design.system == DesignSystem.Material) {
                    FilledTonalIconToggleButton(
                        checked = state.hrmState == BuddyState.ACTIVE,
                        onCheckedChange = { if (it) startHr() else stopHr() },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(IconButtonDefaults.mediumContainerSize(IconButtonDefaults.IconButtonWidthOption.Uniform)),
                        shape = IconButtonDefaults.mediumRoundShape,
                    ) {
                        AnimatedContent(
                            icon
                        ) {
                            Icon(
                                imageVector = it,
                                contentDescription = "Start/Stop",
                                modifier = Modifier.size(IconButtonDefaults.mediumIconSize),
                            )
                        }
                    }
                } else {
                    StyledIconButton(
                        onClick = { if (state.hrmState == BuddyState.INACTIVE) startHr() else stopHr() },
                        hazeInput = hazeInput,
                    ) {
                        AnimatedContent(
                            icon
                        ) {
                            Icon(
                                imageVector = it,
                                contentDescription = "Start/Stop",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onBackground
                            )
                        }
                    }
                }
            }
        )
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            val healthPermissions = rememberPermissionState(HealthPermission.getWritePermission(HeartRateRecord::class))

            val defaultSpatialSpecFloat = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()

            val fastSpatialSpecFloat = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
            val fastSpatialSpecIntOffset = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>()

            AnimatedContent(
                targetState = state.hrmState,
                transitionSpec = { fadeIn(defaultSpatialSpecFloat) togetherWith fadeOut(defaultSpatialSpecFloat) },
                label = "hrm_state"
            ) { buddyState ->
                when (buddyState) {
                    BuddyState.INACTIVE -> {}
                    BuddyState.WAITING -> {
                        Text(
                            text = stringResource(R.string.waiting_ellipsis),
                            style = MaterialTheme.typography.labelSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center
                        )
                    }

                    BuddyState.ACTIVE -> Column(
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        StyledListItem(
                            onClick = null,
                            content = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val bpm = state.currentHeartRate?.bpm ?: 0

                                    // make this reusable
                                    bpm.toString().forEachIndexed { index, digit ->
                                        AnimatedContent(
                                            targetState = digit,
                                            transitionSpec = {
                                                (
                                                    slideInVertically(
                                                        animationSpec = fastSpatialSpecIntOffset,
                                                        initialOffsetY = { it }
                                                    ) + fadeIn(fastSpatialSpecFloat)
                                                ) togetherWith
                                                 (
                                                     slideOutVertically(
                                                        animationSpec = fastSpatialSpecIntOffset,
                                                        targetOffsetY = { -it }
                                                    ) + fadeOut(fastSpatialSpecFloat)
                                                 )
                                            },
                                            label = "bpm_digit_$index"
                                        ) { value ->
                                            Text(
                                                text = value.toString(),
                                                style = MaterialTheme.typography.headlineMediumEmphasized
                                            )
                                        }
                                    }

                                    Text(
                                        text = " bpm",
                                        style = MaterialTheme.typography.headlineMediumEmphasized
                                    )
                                }
                            },
                            supportingContent = {
                                val locale = LocalLocale.current.platformLocale
                                val timePattern = DateFormat.getBestDateTimePattern(
                                    locale,
                                    "jms"
                                )
                                val formatter = DateTimeFormatter.ofPattern(timePattern)

                                val timeString = formatter.format(
                                    Instant.ofEpochMilli(
                                        state.currentHeartRate?.timestamp?.toEpochMilliseconds()
                                            ?: 0
                                    )
                                        .atZone(ZoneId.systemDefault())
                                )

                                Text(
                                    text = timeString,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            },
                            leadingContent = {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .background(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialShapes.SoftBurst.normalized()
                                                .toShape()
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = LocalIcons.current.VitalSigns,
                                        contentDescription = "vital signs",
                                        modifier = Modifier.size(24.dp),
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            },
                            orientation = StyledListItemOrientation.Vertical
                        )

                        HeartRateGraph(
                            samples = uiState.heartRateSamples,
                            alertThreshold = if (settings.hrmAlertEnabled) {
                                settings.hrmAlertThreshold
                            } else {
                                null
                            }
                        )
                    }
                }
            }

            // Einstieg in den Workout-Modus (eigener Screen mit Session-Graph und Zonen).
            StyledListItem(
                contentText = stringResource(R.string.workout),
                onClick = navigateToWorkout,
                supportingText = stringResource(R.string.workout_description),
                leadingContent = {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerLow,
                                MaterialShapes.SoftBurst.normalized()
                                    .toShape()
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = LocalIcons.current.Bolt,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                },
                orientation = StyledListItemOrientation.Vertical
            )

            AnimatedVisibility(visible = !healthPermissions.status.isGranted) {
                StyledListItem(
                    contentText = stringResource(R.string.permission_healthconnect),
                    onClick = { healthPermissions.launchPermissionRequest() },
                    supportingText = stringResource(R.string.permission_description_healthconnect),
                    leadingContent = {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerLow,
                                    MaterialShapes.SoftBurst.normalized()
                                        .toShape()
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = LocalIcons.current.VitalSigns,
                                contentDescription = "vital signs",
                                modifier = Modifier.size(24.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    },
                    orientation = StyledListItemOrientation.Vertical
                )
            }

            StyledToggle(
                label = stringResource(R.string.hrm_auto_start),
                description = stringResource(R.string.hrm_auto_start_description),
                checked = settings.hrmAutoStart,
                onCheckedChange = { enabled ->
                    updateSettings {
                        it.copy(hrmAutoStart = enabled)
                    }
                },
            )

            StyledToggle(
                label = stringResource(R.string.heart_rate_alert),
                description = stringResource(R.string.hrm_alert_description),
                checked = settings.hrmAlertEnabled,
                onCheckedChange = { enabled ->
                    updateSettings {
                        it.copy(hrmAlertEnabled = enabled)
                    }
                    if (enabled && state.hrmState == BuddyState.INACTIVE) {
                        startHr()
                    }
                },
            )

            AnimatedVisibility(
                visible = settings.hrmAlertEnabled && state.hrmState == BuddyState.INACTIVE
            ) {
                Text(
                    text = stringResource(R.string.heart_rate_alerts_disabled_warning),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }

            val sliderValue = remember { mutableFloatStateOf(settings.hrmAlertThreshold.toFloat()) }

            LaunchedEffect(sliderValue) {
                snapshotFlow { sliderValue.floatValue }
                    .debounce(250.milliseconds)
                    .collect { value ->
                        updateSettings {
                            it.copy(hrmAlertThreshold = value.toInt())
                        }
                    }
            }

            StyledSlider(
                label = stringResource(R.string.heart_rate_alert_threshold),
                value = sliderValue.floatValue,
                onValueChange = { sliderValue.floatValue = it },
                valueRange = 120f..200f,
                description = "${sliderValue.floatValue.roundToInt()} bpm",
                independent = true
            )

            Text(
                text = stringResource(R.string.hrm_alert_warning),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp)
            )

            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }
}

/**
 * Live-Graph der Herzfrequenz.
 *
 * Zeichnet die Messungen der letzten [WINDOW_MS] ms (die neueste am rechten Rand) und
 * skaliert die Y-Achse auf den sichtbaren Wertebereich (mindestens 20 bpm Spannweite,
 * damit ein ruhiger Puls keine übertriebenen Ausschläge zeigt).
 *
 * Die Daten kommen aus [AppleUiState.heartRateSamples], also aus den echten Messungen des
 * Geräts – kein Polling, keine zusätzliche Last, wenn die Messung aus ist.
 */
@Composable
private fun HeartRateGraph(
    samples: List<HeartRateSample>,
    modifier: Modifier = Modifier,
    alertThreshold: Int? = null
) {
    val maxWindowMs = 5 * 60_000L

    val newestMs = samples.lastOrNull()?.timestamp?.toEpochMilliseconds() ?: 0L

    // Solange weniger als 5 Minuten Daten vorliegen, auf den vorhandenen Zeitraum zoomen –
    // sonst klebt der Graph beim Start als kurzer Strich am rechten Rand. Mindestens 30 s,
    // damit zwei Messungen nicht zu einer senkrechten Linie werden.
    val spanMs = samples.firstOrNull()
        ?.let { newestMs - it.timestamp.toEpochMilliseconds() }
        ?.let { if (it >= maxWindowMs) maxWindowMs else it.coerceAtLeast(30_000L) }
        ?: maxWindowMs

    val visible = remember(samples) {
        samples.filter { newestMs - it.timestamp.toEpochMilliseconds() <= spanMs }
    }

    val windowTitle = when {
        spanMs >= maxWindowMs -> stringResource(R.string.hr_graph_title)
        spanMs < 60_000L -> stringResource(R.string.hr_graph_span_seconds, (spanMs / 1000L).toInt())
        else -> stringResource(R.string.hr_graph_span_minutes, (spanMs / 60_000L).toInt())
    }

    val lineColor = MaterialTheme.colorScheme.primary
    val fillColor = lineColor.copy(alpha = 0.16f)
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    val cautionColor = MaterialTheme.colorScheme.error
    val labelColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = labelColor)
    val textMeasurer = rememberTextMeasurer()

    // Y-Achse in festen 10er-Schritten. Standardfenster ist 50–100 bpm; passen die Werte
    // nicht hinein, scrollt das Fenster mit (feste Höhe von 50 bpm). Erst wenn die Werte
    // weiter auseinanderliegen als 50 bpm, wächst die Achse. Begrenzt auf 30–200 bpm.
    val minBpm = visible.minOfOrNull { it.bpm } ?: 0
    val maxBpm = visible.maxOfOrNull { it.bpm } ?: 0

    val dataLow = (minBpm / 10) * 10
    val dataHigh = ((maxBpm + 9) / 10) * 10

    var axisLow = 50
    var axisHigh = 100

    if (dataHigh - dataLow <= 50) {
        // Fenster der Breite 50 bpm so verschieben, dass alle Werte hineinpassen.
        when {
            dataHigh > axisHigh -> {
                axisHigh = dataHigh
                axisLow = dataHigh - 50
            }

            dataLow < axisLow -> {
                axisLow = dataLow
                axisHigh = dataLow + 50
            }
        }
    } else {
        axisLow = dataLow
        axisHigh = dataHigh
    }

    axisLow = axisLow.coerceAtLeast(30)
    axisHigh = axisHigh.coerceAtMost(200)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceContainerHigh,
                RoundedCornerShape(28.dp)
            )
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = windowTitle,
                style = MaterialTheme.typography.labelMediumEmphasized,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            Text(
                text = stringResource(R.string.hr_graph_samples, visible.size),
                style = MaterialTheme.typography.labelSmall,
                color = labelColor
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
        ) {
            if (visible.size < 2) {
                Text(
                    text = stringResource(R.string.hr_graph_waiting),
                    style = MaterialTheme.typography.bodySmall,
                    color = labelColor,
                    modifier = Modifier.align(Alignment.Center),
                    textAlign = TextAlign.Center
                )
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    // Linker Streifen für die Achsen-Beschriftung, damit sie nicht auf der Linie liegt.
                    val gutter = 44.dp.toPx()
                    val width = size.width
                    val height = size.height
                    val chartWidth = width - gutter
                    val span = (axisHigh - axisLow).toFloat()

                    fun xOf(ms: Long): Float =
                        gutter + chartWidth * (1f - (newestMs - ms).toFloat() / spanMs)

                    fun yOf(bpm: Int): Float =
                        height * (1f - (bpm - axisLow) / span)

                    // Gitter + Beschriftung in 10er-Schritten. Bei großem Bereich nur jede
                    // zweite Linie beschriften, damit die Labels lesbar bleiben.
                    val stepCount = (axisHigh - axisLow) / 10
                    val labelEvery = if (stepCount > 9) 2 else 1

                    var stepIndex = 0
                    for (value in axisLow..axisHigh step 10) {
                        val y = yOf(value)

                        drawLine(
                            color = gridColor,
                            start = Offset(gutter, y),
                            end = Offset(width, y),
                            strokeWidth = 1.dp.toPx()
                        )

                        if (stepIndex % labelEvery == 0) {
                            val label = textMeasurer.measure(
                                text = value.toString(),
                                style = labelStyle
                            )

                            drawText(
                                textLayoutResult = label,
                                color = labelColor,
                                topLeft = Offset(
                                    x = 0f,
                                    y = (y - label.size.height / 2f)
                                        .coerceIn(0f, height - label.size.height)
                                )
                            )
                        }

                        stepIndex++
                    }

                    // Alarmschwelle (gestrichelt), wenn sie im sichtbaren Bereich liegt
                    if (alertThreshold != null && alertThreshold in axisLow..axisHigh) {
                        val y = yOf(alertThreshold)
                        drawLine(
                            color = cautionColor.copy(alpha = 0.6f),
                            start = Offset(0f, y),
                            end = Offset(width, y),
                            strokeWidth = 1.5.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 14f))
                        )
                    }

                    val line = Path()
                    val area = Path()

                    visible.forEachIndexed { index, sample ->
                        val x = xOf(sample.timestamp.toEpochMilliseconds())
                        val y = yOf(sample.bpm)

                        if (index == 0) {
                            line.moveTo(x, y)
                            area.moveTo(x, height)
                            area.lineTo(x, y)
                        } else {
                            line.lineTo(x, y)
                            area.lineTo(x, y)
                        }
                    }

                    val last = visible.last()
                    val lastX = xOf(last.timestamp.toEpochMilliseconds())
                    val lastY = yOf(last.bpm)

                    area.lineTo(lastX, height)
                    area.close()

                    drawPath(area, fillColor)
                    drawPath(
                        path = line,
                        color = lineColor,
                        style = Stroke(
                            width = 2.5.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                    drawCircle(
                        color = lineColor,
                        radius = 4.dp.toPx(),
                        center = Offset(lastX, lastY)
                    )
                }

            }
        }
    }
}
