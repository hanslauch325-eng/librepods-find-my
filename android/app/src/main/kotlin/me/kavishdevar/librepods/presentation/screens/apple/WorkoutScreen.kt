package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.workout.HeartRateZone
import me.kavishdevar.librepods.workout.WorkoutSample
import me.kavishdevar.librepods.workout.WorkoutState
import kotlin.math.roundToInt

@Composable
fun WorkoutScreenRoute(
    navigateBack: (() -> Unit)?
) {
    val context = LocalContext.current
    val manager = remember(context) {
        (context.applicationContext as LibrePodsApplication).workoutManager
    }

    val state by manager.state.collectAsState()

    WorkoutScreen(
        state = state,
        navigateBack = navigateBack,
        onStart = manager::start,
        onPause = manager::pause,
        onResume = manager::resume,
        onStop = manager::stop
    )
}

/**
 * Workout-Ansicht: Live-Puls, Verlauf der ganzen Session und die Zeitanteile je
 * Herzfrequenz-Zone. Startet/beendet das Workout über den [me.kavishdevar.librepods.workout.WorkoutManager];
 * die Benachrichtigung aktualisiert der Service, weil er die Messwerte empfängt.
 */
@Composable
fun WorkoutScreen(
    state: WorkoutState,
    navigateBack: (() -> Unit)?,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    val scrollState = rememberScrollState()

    StyledScaffold(
        title = stringResource(R.string.workout),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            WorkoutHeader(state = state)

            WorkoutGraph(samples = state.samples)

            WorkoutZoneBars(state = state)

            when {
                !state.active -> {
                    StyledButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onStart
                    ) {
                        Text(
                            text = stringResource(R.string.workout_start),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }

                else -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        StyledButton(
                            modifier = Modifier.weight(1f),
                            onClick = if (state.paused) onResume else onPause
                        ) {
                            Text(
                                text = stringResource(
                                    if (state.paused) R.string.workout_resume else R.string.workout_pause
                                ),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        StyledButton(
                            modifier = Modifier.weight(1f),
                            onClick = onStop
                        ) {
                            Text(
                                text = stringResource(R.string.workout_finish),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }
}

/** Aktueller Puls, Messdauer und Status (läuft / pausiert / beendet). */
@Composable
private fun WorkoutHeader(state: WorkoutState) {
    StyledListItem(
        onClick = null,
        content = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = state.latestBpm?.toString() ?: "–",
                    style = MaterialTheme.typography.headlineMediumEmphasized
                )
                Text(
                    text = " bpm",
                    style = MaterialTheme.typography.headlineMediumEmphasized
                )
            }
        },
        supportingContent = {
            Text(
                text = when {
                    !state.active && state.samples.isEmpty() -> stringResource(R.string.workout_no_session)
                    state.paused -> stringResource(R.string.workout_paused)
                    else -> stringResource(
                        R.string.workout_elapsed,
                        formatWorkoutDuration(state.measuredSeconds)
                    )
                },
                style = MaterialTheme.typography.bodySmall
            )
        },
        leadingContent = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialShapes.SoftBurst.normalized().toShape()
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = LocalIcons.current.VitalSigns,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        },
        orientation = StyledListItemOrientation.Vertical
    )
}

/**
 * Verlauf der gesamten Session. Anders als im Live-Graphen des Herzfrequenz-Screens wird
 * hier nicht auf ein Zeitfenster beschnitten: die X-Achse spannt die komplette Messung.
 */
@Composable
private fun WorkoutGraph(samples: List<WorkoutSample>) {
    val lineColor = MaterialTheme.colorScheme.primary
    val fillColor = lineColor.copy(alpha = 0.16f)
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    val labelColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    val labelStyle: TextStyle = MaterialTheme.typography.labelSmall.copy(color = labelColor)
    val textMeasurer = rememberTextMeasurer()

    val minBpm = samples.minOfOrNull { it.bpm } ?: 0
    val maxBpm = samples.maxOfOrNull { it.bpm } ?: 0

    val dataLow = (minBpm / 10) * 10
    val dataHigh = ((maxBpm + 9) / 10) * 10

    var axisLow = 50
    var axisHigh = 100

    if (dataHigh - dataLow <= 50) {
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
        modifier = Modifier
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
                text = stringResource(R.string.workout),
                style = MaterialTheme.typography.labelMediumEmphasized,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            Text(
                text = formatWorkoutDuration(samples.size),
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
            if (samples.size < 2) {
                Text(
                    text = stringResource(R.string.workout_waiting),
                    style = MaterialTheme.typography.bodySmall,
                    color = labelColor,
                    modifier = Modifier.align(Alignment.Center)
                )
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val gutter = 44.dp.toPx()
                    val width = size.width
                    val height = size.height
                    val chartWidth = width - gutter
                    val span = (axisHigh - axisLow).toFloat()
                    val total = (samples.size - 1).toFloat()

                    fun xOf(index: Int): Float = gutter + chartWidth * (index / total)

                    fun yOf(bpm: Int): Float = height * (1f - (bpm - axisLow) / span)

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
                            val label = textMeasurer.measure(text = value.toString(), style = labelStyle)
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

                    // Zonen-Grenzen als dezente, gestrichelte Linien
                    HeartRateZone.entries.forEach { zone ->
                        if (zone.from in (axisLow + 1) until axisHigh) {
                            val y = yOf(zone.from)
                            drawLine(
                                color = Color(zone.argb).copy(alpha = 0.25f),
                                start = Offset(gutter, y),
                                end = Offset(width, y),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 12f))
                            )
                        }
                    }

                    val line = Path()
                    val area = Path()

                    samples.forEachIndexed { index, sample ->
                        val x = xOf(index)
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

                    val lastX = xOf(samples.lastIndex)
                    val lastY = yOf(samples.last().bpm)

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
                    drawCircle(color = lineColor, radius = 4.dp.toPx(), center = Offset(lastX, lastY))
                }
            }
        }

        if (samples.size >= 2) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = state_MinMax(samples.minOf { it.bpm }, samples.maxOf { it.bpm }),
                    style = MaterialTheme.typography.labelSmall,
                    color = labelColor
                )
                Text(
                    text = "Ø ${samples.sumOf { it.bpm } / samples.size} bpm",
                    style = MaterialTheme.typography.labelSmall,
                    color = labelColor
                )
            }
        }
    }
}

@Composable
private fun WorkoutZoneBars(state: WorkoutState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceContainerHigh,
                RoundedCornerShape(28.dp)
            )
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.workout_zones),
            style = MaterialTheme.typography.labelMediumEmphasized,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )

        HeartRateZone.entries.forEach { zone ->
            val percent = state.zonePercent(zone)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = zone.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    modifier = Modifier.width(52.dp)
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(6.dp)
                        )
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(percent / 100f)
                            .fillMaxSize()
                            .background(Color(zone.argb), RoundedCornerShape(6.dp))
                    )
                }

                Text(
                    text = stringResource(R.string.workout_percent, percent.roundToInt()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    modifier = Modifier
                        .width(48.dp)
                        .padding(start = 8.dp)
                )
            }
        }
    }
}

private fun state_MinMax(min: Int, max: Int): String = "$min–$max bpm"

private fun formatWorkoutDuration(seconds: Int): String =
    "%d:%02d".format(seconds / 60, seconds % 60)
