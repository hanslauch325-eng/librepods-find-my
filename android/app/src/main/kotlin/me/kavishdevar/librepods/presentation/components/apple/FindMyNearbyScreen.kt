/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.components.apple

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.findmy.NearbyFinder
import me.kavishdevar.librepods.findmy.NearbyProximityLevel
import me.kavishdevar.librepods.findmy.NearbyTargetKind
import me.kavishdevar.librepods.findmy.NearbyTargetReading
import java.util.Locale

/**
 * Standard Material 3 BLE RSSI Nearby Finding screen for Charging Case, Left AirPod, and
 * Right AirPod inside the normal LibrePods app.
 */
@Composable
fun FindMyNearbyScreen(
    initialTarget: NearbyTargetKind = NearbyTargetKind.CASE,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val finder = remember(context) { NearbyFinder(context) }
    val state by finder.state.collectAsState()

    var selectedTarget by remember { mutableStateOf(initialTarget) }
    var showDebug by remember { mutableStateOf(true) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        finder.stop()
        finder.start()
    }

    DisposableEffect(finder, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> finder.start()
                Lifecycle.Event.ON_PAUSE -> finder.stop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            finder.stop()
        }
    }

    val focused = state.targets[selectedTarget] ?: NearbyTargetReading(kind = selectedTarget)
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(top = statusTop)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .clickable(onClick = onClose)
            ) {
                Text(
                    text = "‹",
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Find Nearby", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = if (state.isScanning) {
                        "BLE scan active · ${state.derivedMacCount} target MACs"
                    } else {
                        "Scan paused"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (showDebug) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { showDebug = !showDebug }
            ) {
                Text(
                    text = "Debug",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (showDebug) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = navBottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!state.bluetoothEnabled) {
                WarningBanner(
                    title = "Bluetooth is off",
                    body = "Turn on Bluetooth to detect your Charging Case and AirPods nearby."
                )
            } else if (!state.hasScanPermission) {
                WarningBanner(
                    title = "Bluetooth scan permission missing",
                    body = "Nearby Bluetooth scanning permission is required to detect beacons.",
                    actionLabel = "Grant permission",
                    onAction = {
                        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            arrayOf(
                                Manifest.permission.BLUETOOTH_SCAN,
                                Manifest.permission.BLUETOOTH_CONNECT
                            )
                        } else {
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                        }
                        permissionLauncher.launch(perms)
                    }
                )
            }

            if (!state.hasBeaconKeys) {
                WarningBanner(
                    title = "No BeaconStore keys imported",
                    body = "Import Find My keys first to match rotating 0x12 / 0xFCB2 beacons."
                )
            }

            state.errorMessage?.let { err ->
                if (state.bluetoothEnabled && state.hasScanPermission) {
                    WarningBanner(title = "Notice", body = err)
                }
            }

            ProximityRadarCard(
                reading = focused,
                isScanning = state.isScanning
            )

            Text(
                text = "Device Components",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 4.dp)
            )

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                NearbyTargetKind.entries.forEach { kind ->
                    val reading = state.targets[kind] ?: NearbyTargetReading(kind = kind)
                    TargetSelectionCard(
                        reading = reading,
                        selected = selectedTarget == kind,
                        onClick = { selectedTarget = kind }
                    )
                }
            }

            AnimatedVisibility(visible = showDebug) {
                DebugTelemetryCard(
                    focused = focused,
                    allTargets = state.targets,
                    derivedMacCount = state.derivedMacCount,
                    loadedRecordSummary = state.loadedRecordSummary,
                    unmatchedDultSummary = state.unmatchedDultSummary,
                    activeDeviceName = state.activeDeviceName,
                    activeDeviceConnected = state.activeDeviceConnected
                )
            }
        }
    }
}

@Composable
private fun ProximityRadarCard(
    reading: NearbyTargetReading,
    isScanning: Boolean
) {
    val activeColor by animateColorAsState(
        targetValue = proximityColor(reading.proximity, reading.isStale),
        animationSpec = tween(220),
        label = "proximityColor"
    )
    val animatedFraction by animateFloatAsState(
        targetValue = reading.signalLevel.coerceIn(0f, 1f),
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "signalFraction"
    )
    val cardAlpha by animateFloatAsState(
        targetValue = if (reading.isStale) 0.62f else 1f,
        animationSpec = tween(250),
        label = "staleAlpha"
    )

    val pulseTransition = rememberInfiniteTransition(label = "radarPulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (reading.proximity) {
                    NearbyProximityLevel.IMMEDIATE -> 850
                    NearbyProximityLevel.VERY_NEAR -> 1200
                    NearbyProximityLevel.NEAR -> 1650
                    else -> 2200
                },
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseProgress"
    )

    val ringBg = MaterialTheme.colorScheme.surfaceVariant
    val hasLiveSignal = reading.signalLevel > 0f && reading.smoothedRssi != null

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(cardAlpha)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = reading.kind.label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (reading.isOutOfCase) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer
                    ) {
                        Text(
                            text = "Out of case",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            Box(
                modifier = Modifier.size(190.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val maxRadius = size.minDimension / 2f - 8.dp.toPx()

                    drawCircle(
                        color = ringBg,
                        radius = maxRadius,
                        center = center,
                        style = Stroke(width = 2.dp.toPx())
                    )
                    drawCircle(
                        color = ringBg.copy(alpha = 0.65f),
                        radius = maxRadius * 0.66f,
                        center = center,
                        style = Stroke(width = 1.5.dp.toPx())
                    )

                    if (isScanning) {
                        val waveRadius = maxRadius * (0.28f + 0.72f * pulse)
                        val waveAlpha = ((1f - pulse) * if (animatedFraction > 0f) 0.45f else 0.22f)
                        drawCircle(
                            color = activeColor.copy(alpha = waveAlpha),
                            radius = waveRadius,
                            center = center,
                            style = Stroke(width = 3.dp.toPx())
                        )
                    }

                    val coreRadius = maxRadius * (0.28f + 0.62f * animatedFraction)
                    drawCircle(
                        color = activeColor.copy(alpha = 0.18f + 0.22f * animatedFraction),
                        radius = coreRadius,
                        center = center
                    )

                    if (animatedFraction > 0f) {
                        drawArc(
                            color = activeColor,
                            startAngle = -90f,
                            sweepAngle = 360f * animatedFraction,
                            useCenter = false,
                            style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (hasLiveSignal) {
                            String.format(Locale.US, "%.0f", reading.smoothedRssi)
                        } else {
                            "–"
                        },
                        fontSize = 38.sp,
                        fontWeight = FontWeight.Bold,
                        color = activeColor
                    )
                    Text(
                        text = if (hasLiveSignal) "dBm" else "no signal",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = reading.proximity.label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = activeColor,
                textAlign = TextAlign.Center
            )

            Text(
                text = when (reading.proximity) {
                    NearbyProximityLevel.NO_SIGNAL ->
                        "Waiting for BLE packet… Move slowly around the area."
                    NearbyProximityLevel.SIGNAL_LOST ->
                        "No new packet received for over 30 seconds."
                    NearbyProximityLevel.IMMEDIATE ->
                        "Extremely strong signal – the device is right in front of you."
                    NearbyProximityLevel.VERY_NEAR ->
                        "Very strong signal – only a short distance away."
                    NearbyProximityLevel.NEAR ->
                        "Signal detected – move slowly and watch the dBm value."
                    NearbyProximityLevel.FAR ->
                        "Weak signal – keep moving until the dBm value increases."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun TargetSelectionCard(
    reading: NearbyTargetReading,
    selected: Boolean,
    onClick: () -> Unit
) {
    val accent = proximityColor(reading.proximity, reading.isStale)
    val animatedProgress by animateFloatAsState(
        targetValue = reading.signalLevel.coerceIn(0f, 1f),
        animationSpec = tween(180),
        label = "rowProgress"
    )
    val borderColor = when {
        selected -> MaterialTheme.colorScheme.primary
        reading.isOutOfCase -> MaterialTheme.colorScheme.tertiary
        else -> Color.Transparent
    }
    val hasLiveSignal = reading.signalLevel > 0f && reading.smoothedRssi != null

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (selected || reading.isOutOfCase) 1.5.dp else 0.dp,
                color = borderColor,
                shape = RoundedCornerShape(18.dp)
            )
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .alpha(if (reading.isStale) 0.72f else 1f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(accent)
                    )
                    Text(
                        text = reading.kind.label,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    val badge = statusBadgeText(reading)
                    if (badge != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (reading.isOutOfCase) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (reading.isOutOfCase) {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = if (hasLiveSignal) {
                        String.format(Locale.US, "%.0f dBm", reading.smoothedRssi)
                    } else {
                        "–"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = accent
                )
            }

            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = accent,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = reading.proximity.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = reading.msSinceLastPacket?.let { ms ->
                        String.format(Locale.US, "%.1fs ago", ms / 1000f)
                    } ?: if (reading.hasBeaconKey) "Key ready" else "No key",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DebugTelemetryCard(
    focused: NearbyTargetReading,
    allTargets: Map<NearbyTargetKind, NearbyTargetReading>,
    derivedMacCount: Int,
    loadedRecordSummary: String,
    unmatchedDultSummary: String,
    activeDeviceName: String?,
    activeDeviceConnected: Boolean
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Debug telemetry (${focused.kind.label})",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            DebugLine("Source", focused.source.label)
            DebugLine("MAC", focused.matchedMac ?: "–")
            DebugLine("Ratchet / Verif.", focused.ratchetInfo ?: "–")
            DebugLine(
                "RSSI (Raw / Smooth)",
                "${focused.rawRssi?.let { "$it dBm" } ?: "–"} / " +
                    "${focused.smoothedRssi?.let { String.format(Locale.US, "%.1f dBm", it) } ?: "–"}"
            )
            DebugLine(
                "Last packet",
                focused.msSinceLastPacket?.let {
                    String.format(Locale.US, "%.1f s (%d pkts)", it / 1000f, focused.packetCount)
                } ?: "none yet"
            )
            DebugLine(
                "AAP / Device",
                "${activeDeviceName ?: "no device"} (${if (activeDeviceConnected) "connected" else "disconnected"}) · $derivedMacCount MACs"
            )
            if (loadedRecordSummary.isNotBlank()) {
                Text(
                    text = "Records: $loadedRecordSummary",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (unmatchedDultSummary.isNotBlank()) {
                Text(
                    text = "Unmatched 0xFCB2: $unmatchedDultSummary",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            NearbyTargetKind.entries.forEach { kind ->
                val r = allTargets[kind] ?: return@forEach
                val rssiStr = r.smoothedRssi?.let { String.format(Locale.US, "%.0f dBm", it) } ?: "–"
                val ageStr = r.msSinceLastPacket?.let { String.format(Locale.US, "%.1fs", it / 1000f) } ?: "–"
                Text(
                    text = "${kind.label}: ${r.source.label} | ${r.matchedMac ?: "–"} | $rssiStr | $ageStr",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DebugLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun WarningBanner(
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (actionLabel != null && onAction != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onAction)
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onError,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

private fun statusBadgeText(reading: NearbyTargetReading): String? = when {
    reading.isOutOfCase && reading.componentStatus == ComponentStatus.IN_EAR -> "In ear (out of case)"
    reading.isOutOfCase -> "Out of case"
    reading.componentStatus == ComponentStatus.IN_CASE -> "In case"
    reading.hasBeaconKey -> "BeaconStore key"
    else -> null
}

@Composable
private fun proximityColor(level: NearbyProximityLevel, isStale: Boolean): Color {
    if (isStale) return MaterialTheme.colorScheme.outline
    return when (level) {
        NearbyProximityLevel.IMMEDIATE -> Color(0xFF2E7D32)
        NearbyProximityLevel.VERY_NEAR -> Color(0xFF00897B)
        NearbyProximityLevel.NEAR -> MaterialTheme.colorScheme.primary
        NearbyProximityLevel.FAR -> Color(0xFFE65100)
        NearbyProximityLevel.NO_SIGNAL,
        NearbyProximityLevel.SIGNAL_LOST -> MaterialTheme.colorScheme.outline
    }
}
