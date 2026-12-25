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
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.findmy.LeftBehindMonitor
import me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus
import me.kavishdevar.librepods.findmy.LeftBehindUiState
import me.kavishdevar.librepods.findmy.SafeZone
import me.kavishdevar.librepods.utils.SettingsSavedToast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Normale LibrePods-UI für „Bei Zurücklassen benachrichtigen“ (Phase 1):
 * - Ein-/Ausschalter + Trigger-Radius (120–150 m)
 * - Hinweis bei fehlenden BeaconStore-Keys
 * - Schrittweise Berechtigungsabfrage (BLE-Scan, Benachrichtigungen, Standort, Hintergrund-Standort)
 * - Safe-Zone-Verwaltung (aktuellen Ort hinzufügen, Radius anpassen, Löschen)
 * - Einklappbare Debug-/Test-Sektion inkl. „Exit-Trigger jetzt simulieren (15s-Scan)“
 */
@Composable
fun FindMyLeftBehindScreen(
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val monitor = remember(context) {
        (context.applicationContext as? LibrePodsApplication)?.leftBehindMonitor
            ?: LeftBehindMonitor(context.applicationContext)
    }

    val uiState by monitor.state.collectAsState()
    var permTick by remember { mutableIntStateOf(0) }
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    var showBgRationale by remember { mutableStateOf(false) }
    var showAddSafeZoneDialog by remember { mutableStateOf(false) }
    var safeZoneMessage by remember { mutableStateOf<String?>(null) }
    var debugExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(monitor) {
        monitor.refreshKeyStatus()
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permTick++
                monitor.refreshKeyStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val hasScan = remember(permTick) { monitor.hasScanPermission() }
    val hasNotif = remember(permTick) { monitor.hasNotificationPermission() }
    val hasFineLoc = remember(permTick) { monitor.hasFineLocationPermission() }
    val hasBgLoc = remember(permTick) { monitor.hasBackgroundLocationPermission() }

    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        permissionMessage = if (granted) null else "Bluetooth-Scan-Berechtigung wurde abgelehnt."
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        permissionMessage = if (granted) null else "Benachrichtigungs-Berechtigung wurde abgelehnt."
    }

    val fineLocLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        if (granted) {
            permissionMessage = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !monitor.hasBackgroundLocationPermission()) {
                showBgRationale = true
            }
        } else {
            permissionMessage = "Standortberechtigung wurde abgelehnt. Ohne Standort kann kein Exit-Trigger gesetzt werden."
        }
    }

    val bgLocLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        permissionMessage = if (granted) {
            null
        } else {
            "Hintergrund-Standort wurde nicht erteilt. Du kannst ihn bei Bedarf in den App-Einstellungen auf „Immer zulassen“ stellen."
        }
    }

    fun openAppSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Kopfzeile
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
                    "‹",
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Bei Zurücklassen benachrichtigen",
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = uiState.triggerStatus.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Hauptschalter & Radius
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Benachrichtigung beim Zurücklassen",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Warnt dich, wenn du dich ohne Case oder einzelne AirPods entfernst (kein Dauer-BLE-Scan).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = uiState.enabled,
                            onCheckedChange = { enabled ->
                                monitor.setEnabled(enabled)
                                SettingsSavedToast.show(context)
                            }
                        )
                    }

                    if (uiState.triggerDetail.isNotBlank()) {
                        Text(
                            text = "Status: ${uiState.triggerDetail}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Exit-Trigger-Radius",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = "${uiState.exitRadiusMeters.roundToInt()} m",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Slider(
                            value = uiState.exitRadiusMeters,
                            onValueChange = { monitor.setExitRadiusMeters(it) },
                            onValueChangeFinished = { SettingsSavedToast.show(context) },
                            valueRange = LeftBehindUiState.MIN_EXIT_RADIUS_METERS..LeftBehindUiState.MAX_EXIT_RADIUS_METERS,
                            steps = 5
                        )
                    }
                }
            }

            // 2. Hinweis ohne BeaconStore-Keys
            if (!uiState.hasBeaconKeys) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "BeaconStore-Keys erforderlich",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            text = "Es sind noch keine Find-My-Keys importiert. Für eine zuverlässige Erkennung geschlossener Cases und einzelner Buds werden importierte BeaconStore-Keys benötigt. Fehlalarme sind solange blockiert.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            // 3. Berechtigungen
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Berechtigungen",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    PermissionRow(
                        title = "Bluetooth-Scan (BLUETOOTH_SCAN)",
                        subtitle = "Für den einmaligen 15s-Ratchet-Scan nach dem Exit-Trigger",
                        granted = hasScan,
                        onRequest = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                scanLauncher.launch(Manifest.permission.BLUETOOTH_SCAN)
                            } else {
                                fineLocLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                            }
                        }
                    )

                    PermissionRow(
                        title = "Benachrichtigungen (POST_NOTIFICATIONS)",
                        subtitle = "Für High-Priority-Warnungen mit Direkt-Aktionen",
                        granted = hasNotif,
                        onRequest = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    )

                    PermissionRow(
                        title = "Genauer Standort (ACCESS_FINE_LOCATION)",
                        subtitle = "Für Last-Seen-Anker, Exit-Trigger und WLAN-Erkennung",
                        granted = hasFineLoc,
                        onRequest = {
                            fineLocLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                        }
                    )

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        PermissionRow(
                            title = "Hintergrund-Standort (Immer zulassen)",
                            subtitle = if (hasFineLoc) {
                                "Erkennt das Entfernen auch bei gesperrtem Bildschirm"
                            } else {
                                "Bitte zuerst „Genauer Standort“ erteilen"
                            },
                            granted = hasBgLoc,
                            enabled = hasFineLoc,
                            onRequest = { showBgRationale = true }
                        )
                    }

                    permissionMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    if (!hasScan || !hasNotif || !hasFineLoc || !hasBgLoc) {
                        OutlinedButton(
                            onClick = ::openAppSettings,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("App-Einstellungen öffnen")
                        }
                    }
                }
            }

            // 4. Safe Zones
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Safe Zones (Ausnahme-Orte)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "An diesen Orten (oder im verknüpften WLAN) werden Zurücklass-Warnungen unterdrückt.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Button(
                        onClick = {
                            safeZoneMessage = null
                            showAddSafeZoneDialog = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Aktuellen Ort als Safe Zone hinzufügen")
                    }

                    safeZoneMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    if (uiState.safeZones.isEmpty()) {
                        Text(
                            text = "Noch keine Safe Zones gespeichert.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        uiState.safeZones.forEach { zone ->
                            SafeZoneCard(
                                zone = zone,
                                onRadiusChange = { monitor.updateSafeZoneRadius(zone.id, it) },
                                onRadiusFinished = { SettingsSavedToast.show(context) },
                                onDelete = {
                                    monitor.removeSafeZone(zone.id)
                                    SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                }
            }

            // 5. Einklappbare Debug-/Test-Sektion
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { debugExpanded = !debugExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Debug & Test",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (debugExpanded) "▲ Einklappen" else "▼ Aufklappen",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    AnimatedVisibility(visible = debugExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val anchor = uiState.lastSeenAnchor
                            val timeFmt = remember { SimpleDateFormat("dd.MM. HH:mm:ss", Locale.getDefault()) }

                            DebugLine(
                                label = "Trigger-Status",
                                value = buildString {
                                    append(uiState.triggerStatus.label)
                                    uiState.lastDistanceMeters?.let { append(" (Distanz: ${it.roundToInt()} m)") }
                                }
                            )
                            DebugLine(
                                label = "BeaconStore-Keys",
                                value = if (uiState.hasBeaconKeys) {
                                    uiState.availableBeaconKinds.joinToString(", ") { it.label }
                                } else {
                                    "Keine importiert"
                                }
                            )
                            DebugLine(
                                label = "Last-Seen-Anker",
                                value = if (anchor == null) {
                                    "Noch kein Anker"
                                } else {
                                    buildString {
                                        append(timeFmt.format(Date(anchor.timestampMs)))
                                        append(" • ${anchor.source}\n")
                                        anchor.location?.let {
                                            append("%.5f, %.5f (±%.0f m)".format(Locale.US, it.latitude, it.longitude, it.accuracyMeters))
                                        } ?: append("Kein GPS-Fix")
                                        anchor.wifiSsid?.let { append("\nWLAN: $it") }
                                        append("\nBuds außerhalb Case: L=${anchor.budState.leftOutOfCase}, R=${anchor.budState.rightOutOfCase}")
                                    }
                                }
                            )
                            DebugLine(
                                label = "Safe-Zone-Status",
                                value = uiState.matchingSafeZoneName?.let { "In Safe Zone „$it“" }
                                    ?: "Außerhalb aller Safe Zones"
                            )
                            DebugLine(
                                label = "Anti-Spam-Flag",
                                value = if (uiState.notifiedForCurrentSeparation) "Aktiv (bereits gewarnt)" else "Bereit"
                            )

                            uiState.lastScanOutcome?.let { outcome ->
                                DebugLine(
                                    label = "Letzter 15s-Scan (${timeFmt.format(Date(outcome.timestampMs))})",
                                    value = buildString {
                                        append(outcome.summary)
                                        if (outcome.matchedDetails.isNotEmpty()) {
                                            append("\nTreffer:\n")
                                            outcome.matchedDetails.forEach { (k, v) ->
                                                append("• ${k.label}: $v\n")
                                            }
                                        }
                                    }.trimEnd()
                                )
                            }

                            Button(
                                onClick = { monitor.simulateExitTriggerNow() },
                                enabled = !uiState.isScanningNow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    if (uiState.isScanningNow) {
                                        "15s-Ratchet-Scan läuft … (${uiState.scanSecondsRemaining} s)"
                                    } else {
                                        "Exit-Trigger jetzt simulieren (15s-Scan)"
                                    }
                                )
                            }

                            if (uiState.notifiedForCurrentSeparation) {
                                OutlinedButton(
                                    onClick = { monitor.resetAntiSpamForTest() },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Anti-Spam-Flag zurücksetzen")
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (showBgRationale) {
        AlertDialog(
            onDismissRequest = { showBgRationale = false },
            title = { Text("Hintergrund-Standort erklären") },
            text = {
                Text(
                    "Damit LibrePods ohne dauerhaften BLE-Scan erkennt, dass du dich mehr als " +
                        "${uiState.exitRadiusMeters.roundToInt()} m von deinen AirPods entfernt hast, " +
                        "wird die Standortberechtigung „Immer zulassen“ benötigt. Es werden keine Standortdaten hochgeladen."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBgRationale = false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            bgLocLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        }
                    }
                ) {
                    Text("Weiter")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBgRationale = false }) {
                    Text("Abbrechen")
                }
            }
        )
    }

    if (showAddSafeZoneDialog) {
        AddSafeZoneDialog(
            onDismiss = { showAddSafeZoneDialog = false },
            onConfirm = { name, radius, includeWifi ->
                showAddSafeZoneDialog = false
                scope.launch {
                    val res = monitor.addCurrentLocationAsSafeZone(name, radius, includeWifi)
                    safeZoneMessage = res.fold(
                        onSuccess = {
                            SettingsSavedToast.show(context)
                            "Safe Zone „${it.name}“ gespeichert (${it.radiusMeters.roundToInt()} m)."
                        },
                        onFailure = { it.message ?: "Standort konnte nicht ermittelt werden." }
                    )
                }
            }
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    enabled: Boolean = true,
    onRequest: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = (if (granted) "✓ " else "○ ") + title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (granted) FontWeight.Normal else FontWeight.Medium,
                color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!granted) {
            OutlinedButton(onClick = onRequest, enabled = enabled) {
                Text("Erlauben")
            }
        }
    }
}

@Composable
private fun SafeZoneCard(
    zone: SafeZone,
    onRadiusChange: (Float) -> Unit,
    onRadiusFinished: () -> Unit,
    onDelete: () -> Unit
) {
    var localRadius by remember(zone.id, zone.radiusMeters) { mutableFloatStateOf(zone.radiusMeters) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = zone.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = buildString {
                            append("%.5f, %.5f • %d m".format(Locale.US, zone.latitude, zone.longitude, localRadius.roundToInt()))
                            zone.wifiSsid?.let { append(" • WLAN: $it") }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onDelete) {
                    Text("Löschen", color = MaterialTheme.colorScheme.error)
                }
            }
            Slider(
                value = localRadius,
                onValueChange = {
                    localRadius = it
                    onRadiusChange(it)
                },
                onValueChangeFinished = onRadiusFinished,
                valueRange = 50f..500f,
                steps = 8
            )
        }
    }
}

@Composable
private fun AddSafeZoneDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, radiusMeters: Float, includeWifi: Boolean) -> Unit
) {
    var name by remember { mutableStateOf("Zuhause") }
    var radius by remember { mutableFloatStateOf(150f) }
    var includeWifi by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Safe Zone hinzufügen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name (z. B. Zuhause, Büro)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Column {
                    Text("Radius: ${radius.roundToInt()} m", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = radius,
                        onValueChange = { radius = it },
                        valueRange = 50f..500f,
                        steps = 8
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Aktuelles WLAN mit speichern", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = includeWifi, onCheckedChange = { includeWifi = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name, radius, includeWifi) }) {
                Text("Speichern")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Abbrechen")
            }
        }
    )
}

@Composable
private fun DebugLine(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
