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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.BasicComponentDefaults
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import io.github.suqi8.coui.kmp.basic.ProgressIndicatorDefaults
import io.github.suqi8.coui.kmp.basic.Slider
import io.github.suqi8.coui.kmp.basic.Switch
import io.github.suqi8.coui.kmp.basic.TagView
import io.github.suqi8.coui.kmp.basic.TagViewDefaults
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextField
import io.github.suqi8.coui.kmp.basic.TextFieldMode
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.basic.Close
import io.github.suqi8.coui.kmp.icon.extended.Back
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.SliderPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.R as coreR
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.debug.CaseLocationFetcher
import me.kavishdevar.librepods.debug.FindMyAutoRefresh
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.BudSoundPlayer
import me.kavishdevar.librepods.findmy.BudSoundTarget
import me.kavishdevar.librepods.findmy.CaseSoundMode
import me.kavishdevar.librepods.findmy.CaseSoundPhase
import me.kavishdevar.librepods.findmy.CaseSoundPlayer
import me.kavishdevar.librepods.findmy.FindMyPython
import me.kavishdevar.librepods.findmy.NearbyFinder
import me.kavishdevar.librepods.findmy.NearbyProximityLevel
import me.kavishdevar.librepods.findmy.NearbyTargetKind
import me.kavishdevar.librepods.findmy.NearbyTargetReading
import me.kavishdevar.librepods.presentation.activities.CouiCardSection
import me.kavishdevar.librepods.presentation.activities.CouiPage
import me.kavishdevar.librepods.presentation.activities.CouiTopBarStyle
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.util.Locale

/** COUI 17 styled Find My gateway used exclusively by the ColorOS fallback settings activity. */
@Composable
fun ColorOsFindMyGateway(onClose: () -> Unit) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }
    var hasKeys by remember { mutableStateOf(keys.exists()) }

    if (hasKeys) {
        ColorOsFindMyMapScreen(
            onClose = onClose,
            onNeedsLogin = { hasKeys = false }
        )
        return
    }

    CouiPage(
        title = "Find My",
        onBack = onClose,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        item(key = "login_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Box(modifier = Modifier.padding(6.dp)) {
                    FindMyLoginCard(
                        backdrop = rememberLayerBackdrop(),
                        onKeysRecovered = { hasKeys = true }
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorOsFindMyMapScreen(
    onClose: () -> Unit,
    onNeedsLogin: () -> Unit
) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }
    val account = remember(context) { FindMyKeyVault.forAccount(context) }
    val locations = remember(context) { FindMyKeyVault.forLocation(context) }
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme

    var items by remember { mutableStateOf<List<FindMyItem>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var showNearby by remember { mutableStateOf(false) }
    var showLeftBehind by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var autoEnabled by remember { mutableStateOf(FindMyAutoRefresh.isEnabled(context)) }
    var autoInfo by remember { mutableStateOf(FindMyAutoRefresh.lastRun(context)) }

    val leftBehindMonitor = remember(context) {
        (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
    }
    val leftBehindState = leftBehindMonitor?.state?.collectAsState()?.value

    suspend fun reload() {
        val snapshot = withContext(Dispatchers.IO) { readItems(keys, locations) }
        items = snapshot.first
        autoInfo = FindMyAutoRefresh.lastRun(context)
        autoEnabled = FindMyAutoRefresh.isEnabled(context)
    }

    LaunchedEffect(keys, locations) { reload() }

    remember(context) {
        Configuration.getInstance().apply {
            load(context, context.getSharedPreferences("osmdroid", android.content.Context.MODE_PRIVATE))
            userAgentValue = "LibrePodsApp/" + context.packageName
        }
        true
    }

    // Always pick the newer report per part: iCloud Find My vs local Bluetooth/BLE sighting
    val mergedItems = remember(items, leftBehindState) {
        val anchor = leftBehindState?.lastSeenAnchor
        val sightings = leftBehindState?.targetSightings.orEmpty()
        items.map { item ->
            val kind = when (item.record.lowercase(Locale.ROOT)) {
                "left" -> NearbyTargetKind.LEFT_BUD
                "right" -> NearbyTargetKind.RIGHT_BUD
                else -> NearbyTargetKind.CASE
            }
            val localSighting = sightings[kind]
            val localPoint = when {
                localSighting != null -> FindMyPoint(
                    publishedAtEpochMs = localSighting.timestampMs,
                    latitude = localSighting.location.latitude,
                    longitude = localSighting.location.longitude,
                    accuracy = localSighting.location.accuracyMeters.toInt().coerceAtLeast(1),
                    confidence = 100,
                    sourceLabel = "Local"
                )
                anchor?.location != null -> FindMyPoint(
                    publishedAtEpochMs = anchor.timestampMs,
                    latitude = anchor.location.latitude,
                    longitude = anchor.location.longitude,
                    accuracy = anchor.location.accuracyMeters.toInt().coerceAtLeast(1),
                    confidence = 100,
                    sourceLabel = "Local"
                )
                else -> null
            }
            val icloudPoint = item.latest
            val winner = when {
                localPoint != null && (icloudPoint == null || localPoint.publishedAtEpochMs > icloudPoint.publishedAtEpochMs) ->
                    localPoint
                else -> icloudPoint
            }
            item.copy(latest = winner)
        }
    }

    val points = mergedItems.mapNotNull { item -> item.latest?.let { item to it } }
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val debugMode = LocalDebugMode.current

    val caseBmp = remember(context) {
        runCatching { BitmapFactory.decodeResource(context.resources, coreR.drawable.img_airpods_pro_3_case) }.getOrNull()
    }
    val budsBmp = remember(context) {
        runCatching { BitmapFactory.decodeResource(context.resources, coreR.drawable.img_airpods_pro_3_buds) }.getOrNull()
    }
    val leftBmp = remember(budsBmp) {
        budsBmp?.let { runCatching { Bitmap.createBitmap(it, 0, 0, it.width / 2, it.height) }.getOrNull() }
    }
    val rightBmp = remember(budsBmp) {
        budsBmp?.let { runCatching { Bitmap.createBitmap(it, it.width / 2, 0, it.width - it.width / 2, it.height) }.getOrNull() }
    }

    fun findComponent(vararg needles: String): FindMyItem? =
        mergedItems.firstOrNull { item ->
            val low = item.label.lowercase(Locale.ROOT)
            needles.any { low.contains(it) }
        }

    val caseItem = findComponent("case", "ladecase", "etui") ?: mergedItems.getOrNull(0)
    val leftItem = findComponent("left", "links", "linker") ?: mergedItems.getOrNull(1)
    val rightItem = findComponent("right", "rechts", "rechter") ?: mergedItems.getOrNull(2)

    fun triggerSyncNow() {
        if (busy) return
        scope.launch {
            busy = true
            status = loc("Synchronizing location…", "Standort wird synchronisiert…")
            val report = runCatching {
                val lines = StringBuilder()
                var newest = ""
                var reports = 0
                withContext(Dispatchers.IO) {
                    FindMyPython.ensureStarted(context)
                    CaseLocationFetcher(
                        context,
                        keys,
                        account,
                        locations,
                        FindMyPython.anisette(),
                        refreshToken = {
                            val body = importer.refreshTokens()
                            val json = runCatching { JSONObject(body) }.getOrNull()
                            if (json?.optBoolean("ok") == true && json.optBoolean("hasToken")) {
                                account.save(body)
                                body
                            } else null
                        }
                    ).run(24) { line ->
                        lines.append(line).append('\n')
                        if (line.startsWith("neuester:")) newest = line.removePrefix("neuester:").trim()
                        if (line.contains("Report(s)")) {
                            reports = Regex("""(\d+) Report\(s\)""")
                                .find(line)?.groupValues?.get(1)?.toIntOrNull() ?: reports
                        }
                    }
                    FindMyAutoRefresh.recordRun(
                        context,
                        if (newest.isNotEmpty()) newest else "$reports Report(s)"
                    )
                }
                lines.toString()
            }
            status = summarize(report.getOrNull() ?: report.exceptionOrNull()?.message)
            reload()
            busy = false
        }
    }

    BackHandler(enabled = showNearby || showLeftBehind || expanded) {
        when {
            showNearby -> showNearby = false
            showLeftBehind -> showLeftBehind = false
            else -> expanded = false
        }
    }

    if (showNearby) {
        val initialTarget = when (selected?.lowercase(Locale.ROOT)) {
            "left" -> NearbyTargetKind.LEFT_BUD
            "right" -> NearbyTargetKind.RIGHT_BUD
            else -> NearbyTargetKind.CASE
        }
        ColorOsFindMyNearbyScreen(
            initialTarget = initialTarget,
            caseBmp = caseBmp,
            leftBmp = leftBmp,
            rightBmp = rightBmp,
            onClose = { showNearby = false }
        )
        return
    }

    if (showLeftBehind) {
        ColorOsFindMyLeftBehindScreen(
            onClose = { showLeftBehind = false }
        )
        return
    }

    if (expanded) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.backgroundWithCard)
        ) {
            ColorOsOsmMap(
                points = points,
                selected = selected,
                onMapClick = { expanded = false },
                modifier = Modifier.fillMaxSize()
            )
            Box(modifier = Modifier.padding(top = statusTop + 10.dp, start = 16.dp)) {
                IconButton(onClick = { expanded = false }) {
                    Icon(
                        imageVector = COUIIcons.Back,
                        contentDescription = "Back",
                        tint = colors.labelPrimary,
                    )
                }
            }
        }
        return
    }

    CouiPage(
        title = "Find My",
        onBack = onClose,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        // Map Card
        item(key = "map_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                ) {
                    ColorOsOsmMap(
                        points = points,
                        selected = selected,
                        onMapClick = { expanded = true },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (points.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(12.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.Black.copy(alpha = 0.68f))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = loc(
                                    "No sighting yet. Tap Synchronize below.",
                                    "Noch keine Sichtung. Unten auf Synchronisieren tippen."
                                ),
                                color = Color.White,
                                style = COUITheme.textStyles.bodyXS,
                            )
                        }
                    }
                }
            }
        }

        // Devices Card (Case / Left AirPod / Right AirPod)
        item(key = "devices_card") {
            val componentRows = listOf(
                Triple(loc("Charging Case", "Ladecase"), caseBmp, caseItem),
                Triple(loc("Left AirPod", "Linker AirPod"), leftBmp, leftItem),
                Triple(loc("Right AirPod", "Rechter AirPod"), rightBmp, rightItem)
            )
            CouiCardSection(title = loc("Devices", "Geräte")) {
                componentRows.forEach { (title, bmp, item) ->
                    item {
                        val isSelected = item != null && selected == item.record
                        val latest = item?.latest
                        val summaryText = if (latest != null) {
                            val ageMin = ((System.currentTimeMillis() - latest.publishedAtEpochMs) / 60_000L).coerceAtLeast(0L)
                            val ageText = when {
                                ageMin < 1L -> loc("Just now", "Gerade eben")
                                ageMin < 60L -> loc("${ageMin}m ago", "vor ${ageMin} Min.")
                                else -> loc("${ageMin / 60}h ago", "vor ${ageMin / 60} Std.")
                            }
                            "$ageText · ${latest.sourceLabel} • ${String.format(Locale.US, "%.4f, %.4f", latest.latitude, latest.longitude)}"
                        } else {
                            loc("No location available yet", "Noch kein Standort verfügbar")
                        }
                        BasicComponent(
                            title = title,
                            summary = summaryText,
                            selected = isSelected,
                            enabled = item != null,
                            onClick = if (item != null) {
                                { selected = if (selected == item.record) null else item.record }
                            } else null,
                            startAction = {
                                Box(
                                    modifier = Modifier
                                        .size(46.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(colors.container4),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = title,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.size(36.dp)
                                        )
                                    }
                                }
                            },
                            endActions = if (latest != null) {
                                {
                                    Button(
                                        onClick = { colorOsNavigate(context, latest.latitude, latest.longitude) },
                                        minWidth = ButtonDefaults.MinWidthSmall,
                                        minHeight = ButtonDefaults.MinHeightSmall,
                                        insideMargin = ButtonDefaults.InsideMarginSmall,
                                        colors = ButtonDefaults.buttonColors(
                                            color = colors.secondary,
                                            contentColor = colors.primaryText
                                        )
                                    ) {
                                        Text(
                                            text = loc("Route", "Route"),
                                            style = ButtonDefaults.textStyleSmall(),
                                        )
                                    }
                                }
                            } else null
                        )
                    }
                }
            }
        }

        // Nearby Finding & Notify When Left Behind entries (English)
        item(key = "nearby_entry") {
            val lbZoneCount = leftBehindState?.safeZones?.size ?: 0
            val lbSummary = if (leftBehindState?.enabled == true) {
                if (lbZoneCount > 0) "On • $lbZoneCount Safe ${if (lbZoneCount == 1) "Zone" else "Zones"}" else "On"
            } else {
                "Off"
            }
            CouiCardSection(title = "Nearby & Alerts") {
                item {
                    ArrowPreference(
                        title = "Find Nearby",
                        summary = "Locate Charging Case, Left & Right AirPod via Bluetooth signal",
                        onClick = { showNearby = true }
                    )
                }
                item {
                    ArrowPreference(
                        title = "Notify When Left Behind",
                        summary = lbSummary,
                        onClick = { showLeftBehind = true }
                    )
                }
            }
        }

        // Synchronization section
        item(key = "sync_section") {
            CouiCardSection(title = loc("Synchronization", "Synchronisierung")) {
                item {
                    BasicComponent(
                        title = if (busy) loc("Synchronizing…", "Synchronisiere…")
                        else loc("Synchronize location now", "Standort jetzt synchronisieren"),
                        titleColor = BasicComponentDefaults.titleColor(
                            color = if (busy) colors.labelSecondary else colors.labelPrimary
                        ),
                        summary = status,
                        enabled = !busy,
                        onClick = { triggerSyncNow() }
                    )
                }
                item {
                    SwitchPreference(
                        title = loc("Synchronize automatically", "Automatisch synchronisieren"),
                        summary = autoInfo?.let {
                            loc("Updates every 15 min • $it", "Aktualisiert alle 15 Min. • $it")
                        } ?: loc("Updates every 15 minutes in background.", "Aktualisiert alle 15 Minuten im Hintergrund."),
                        checked = autoEnabled,
                        enabled = true,
                        onCheckedChange = { enabled ->
                            autoEnabled = enabled
                            FindMyAutoRefresh.setEnabled(context, enabled)
                            autoInfo = FindMyAutoRefresh.lastRun(context)
                        }
                    )
                }
            }
        }

        if (!account.exists()) {
            item(key = "signin_prompt") {
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = loc(
                                "iCloud sign-in required for location sync. Tap to sign in.",
                                "Für den Abruf fehlt die iCloud-Anmeldung. Tippen zum Anmelden."
                            ),
                            onClick = onNeedsLogin
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorOsOsmMap(
    points: List<Pair<FindMyItem, FindMyPoint>>,
    selected: String?,
    onMapClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val mapView = remember {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            minZoomLevel = 4.0
            maxZoomLevel = 19.0
            controller.setZoom(15.0)
            controller.setCenter(
                points.firstOrNull()?.second?.let { GeoPoint(it.latitude, it.longitude) }
                    ?: GeoPoint(51.163375, 10.447683)
            )
        }
    }

    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose { mapView.onPause() }
    }

    val pinIcon = remember(context) { buildColorOsLocationMarker(context) }
    LaunchedEffect(points, selected) {
        mapView.overlays.clear()
        mapView.overlays.add(
            org.osmdroid.views.overlay.MapEventsOverlay(object : org.osmdroid.events.MapEventsReceiver {
                override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                    onMapClick()
                    return true
                }
                override fun longPressHelper(p: GeoPoint?): Boolean = false
            })
        )
        points.forEach { (item, point) ->
            val marker = Marker(mapView).apply {
                position = GeoPoint(point.latitude, point.longitude)
                title = item.label
                snippet = "${ago(point.publishedAtEpochMs)} · ${point.sourceLabel}"
                icon = pinIcon
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                setOnMarkerClickListener { _, _ ->
                    onMapClick()
                    true
                }
            }
            mapView.overlays.add(marker)
        }
        mapView.invalidate()
        if (selected != null) {
            val selectedPoint = points.firstOrNull { it.first.record == selected }?.second
            if (selectedPoint != null) {
                mapView.controller.animateTo(GeoPoint(selectedPoint.latitude, selectedPoint.longitude))
            }
        } else if (points.isNotEmpty()) {
            runCatching {
                var north = points.maxOf { it.second.latitude }
                var south = points.minOf { it.second.latitude }
                var east = points.maxOf { it.second.longitude }
                var west = points.minOf { it.second.longitude }
                val minSpan = 0.008
                if (north - south < minSpan) {
                    val midLat = (north + south) / 2.0
                    north = midLat + minSpan / 2.0
                    south = midLat - minSpan / 2.0
                }
                if (east - west < minSpan) {
                    val midLon = (east + west) / 2.0
                    east = midLon + minSpan / 2.0
                    west = midLon - minSpan / 2.0
                }
                val bbox = org.osmdroid.util.BoundingBox(north, east, south, west)
                mapView.zoomToBoundingBox(bbox, true, 100)
            }
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

private fun buildColorOsLocationMarker(context: android.content.Context): android.graphics.drawable.BitmapDrawable {
    val d = context.resources.displayMetrics.density
    val sz = (44f * d).toInt()
    val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
    val c = android.graphics.Canvas(bmp)
    val cx = sz / 2f
    val cy = sz / 2f
    val r = 18f * d
    val shadowPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.argb(55, 0, 0, 0)
    }
    c.drawCircle(cx, cy + 1.5f * d, r + 1.5f * d, shadowPaint)
    val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
    }
    c.drawCircle(cx, cy, r, bgPaint)
    val pinPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.parseColor("#1677FF")
    }
    val pr = 7.2f * d
    val py = cy - 2.2f * d
    val pinPath = android.graphics.Path().apply {
        addCircle(cx, py, pr, android.graphics.Path.Direction.CW)
        moveTo(cx - pr * 0.88f, py + pr * 0.45f)
        lineTo(cx, cy + 9.5f * d)
        lineTo(cx + pr * 0.88f, py + pr * 0.45f)
        close()
    }
    c.drawPath(pinPath, pinPaint)
    c.drawCircle(cx, py, 2.7f * d, bgPaint)
    return android.graphics.drawable.BitmapDrawable(context.resources, bmp)
}

private fun colorOsNavigate(context: android.content.Context, latitude: Double, longitude: Double) {
    val navigation = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("google.navigation:q=$latitude,$longitude&mode=d")
    ).setPackage("com.google.android.apps.maps")
    if (runCatching { context.startActivity(navigation) }.isSuccess) return
    val fallback = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("geo:$latitude,$longitude?q=$latitude,$longitude(FindMy)")
    )
    runCatching { context.startActivity(fallback) }
}

/**
 * Authentic COUI 17 BLE Nearby Finding screen for the ColorOS fallback UI (English).
 * Displays live dBm (no percentages), AirPods Pro 3 artwork per component, out-of-case badges,
 * and collapsible debug telemetry.
 */
@Composable
private fun ColorOsFindMyNearbyScreen(
    initialTarget: NearbyTargetKind,
    caseBmp: Bitmap?,
    leftBmp: Bitmap?,
    rightBmp: Bitmap?,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val finder = remember(context) { NearbyFinder(context) }
    val budSoundPlayer = remember(context) { BudSoundPlayer(context) }
    val caseSoundPlayer = remember(context) {
        CaseSoundPlayer(context).apply { setMode(CaseSoundMode.AUTO) }
    }
    val state by finder.state.collectAsState()
    val budSoundState by budSoundPlayer.state.collectAsState()
    val caseSoundState by caseSoundPlayer.state.collectAsState()
    val colors = COUITheme.colorScheme

    var selectedTarget by remember { mutableStateOf(initialTarget) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        finder.stop()
        finder.start()
    }

    DisposableEffect(finder, budSoundPlayer, caseSoundPlayer, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    finder.start()
                    budSoundPlayer.startMonitoring()
                    caseSoundPlayer.refreshOwnerBridgeStatus()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    finder.stop()
                    budSoundPlayer.stopMonitoring()
                    budSoundPlayer.stop()
                    caseSoundPlayer.stopSound()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            finder.stop()
            budSoundPlayer.release()
            caseSoundPlayer.close()
        }
    }

    val focused = state.targets[selectedTarget] ?: NearbyTargetReading(kind = selectedTarget)

    fun accentFor(level: NearbyProximityLevel, stale: Boolean): Color {
        if (stale || level == NearbyProximityLevel.NO_SIGNAL || level == NearbyProximityLevel.SIGNAL_LOST) {
            return colors.labelSecondary
        }
        return when (level) {
            NearbyProximityLevel.IMMEDIATE -> colors.green
            NearbyProximityLevel.VERY_NEAR -> colors.primary
            NearbyProximityLevel.NEAR -> colors.blue
            NearbyProximityLevel.FAR -> colors.orange
            NearbyProximityLevel.NO_SIGNAL,
            NearbyProximityLevel.SIGNAL_LOST -> colors.labelSecondary
        }
    }

    val activeColor by animateColorAsState(
        targetValue = accentFor(focused.proximity, focused.isStale),
        animationSpec = tween(220),
        label = "cosNearbyColor"
    )
    val animatedLevel by animateFloatAsState(
        targetValue = focused.signalLevel.coerceIn(0f, 1f),
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "cosNearbyLevel"
    )
    val pulseTransition = rememberInfiniteTransition(label = "cosPulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (focused.proximity) {
                    NearbyProximityLevel.IMMEDIATE -> 850
                    NearbyProximityLevel.VERY_NEAR -> 1200
                    NearbyProximityLevel.NEAR -> 1650
                    else -> 2200
                },
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "cosPulseVal"
    )
    val ringBg = colors.divider
    val hasSignal = focused.signalLevel > 0f && focused.smoothedRssi != null

    CouiPage(
        title = "Find Nearby",
        subtitle = if (state.isScanning) {
            "BLE scan active · ${state.derivedMacCount} target MACs"
        } else {
            "Scan paused"
        },
        onBack = {
            budSoundPlayer.stop()
            caseSoundPlayer.stopSound()
            onClose()
        },
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        if (!state.bluetoothEnabled) {
            item(key = "bt_off") {
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = "Bluetooth is off",
                            titleColor = BasicComponentDefaults.titleColor(color = colors.error),
                            summary = "Turn on Bluetooth to locate your AirPods nearby."
                        )
                    }
                }
            }
        } else if (!state.hasScanPermission) {
            item(key = "bt_perm") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Bluetooth scan permission is required for Nearby Finding.",
                            style = COUITheme.textStyles.bodyL,
                            color = colors.labelPrimary
                        )
                        Button(
                            onClick = {
                                val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_SCAN,
                                        Manifest.permission.BLUETOOTH_CONNECT
                                    )
                                } else {
                                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                                }
                                permissionLauncher.launch(perms)
                            },
                            colors = ButtonDefaults.buttonColorsPrimary()
                        ) {
                            Text("Grant permission")
                        }
                    }
                }
            }
        }

        // COUI 17 Radar Card (direct dBm, no %)
        item(key = "radar_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (focused.isStale) 0.65f else 1f)
                        .padding(horizontal = 20.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = focused.kind.label,
                            style = COUITheme.textStyles.headlineXS,
                            color = colors.labelPrimary
                        )
                        if (focused.isOutOfCase) {
                            TagView(
                                text = "Out of case",
                                colors = TagViewDefaults.tagViewColors(
                                    containerColor = colors.secondary,
                                    contentColor = colors.primaryText
                                )
                            )
                        }
                    }

                    Box(
                        modifier = Modifier.size(185.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val maxR = size.minDimension / 2f - 8.dp.toPx()
                            drawCircle(ringBg, maxR, center, style = Stroke(width = 1.8.dp.toPx()))
                            drawCircle(ringBg.copy(alpha = ringBg.alpha * 0.7f), maxR * 0.66f, center, style = Stroke(width = 1.4.dp.toPx()))
                            if (state.isScanning) {
                                val waveR = maxR * (0.28f + 0.72f * pulse)
                                val waveAlpha = (1f - pulse) * if (animatedLevel > 0f) 0.45f else 0.2f
                                drawCircle(activeColor.copy(alpha = waveAlpha), waveR, center, style = Stroke(width = 2.6.dp.toPx()))
                            }
                            drawCircle(activeColor.copy(alpha = 0.16f + 0.22f * animatedLevel), maxR * (0.28f + 0.62f * animatedLevel), center)
                            if (animatedLevel > 0f) {
                                drawArc(
                                    color = activeColor,
                                    startAngle = -90f,
                                    sweepAngle = 360f * animatedLevel,
                                    useCenter = false,
                                    style = Stroke(width = 5.5.dp.toPx(), cap = StrokeCap.Round)
                                )
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = if (hasSignal) String.format(Locale.US, "%.0f", focused.smoothedRssi) else "–",
                                fontSize = 36.sp,
                                fontWeight = FontWeight.Bold,
                                color = activeColor
                            )
                            Text(
                                text = if (hasSignal) "dBm" else "no signal",
                                style = COUITheme.textStyles.bodyXS,
                                color = colors.labelSecondary
                            )
                        }
                    }

                    Text(
                        text = focused.proximity.label,
                        style = COUITheme.textStyles.headlineXS,
                        color = activeColor,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Device Components Card
        item(key = "components_card") {
            val rows = listOf(
                Triple(NearbyTargetKind.CASE, caseBmp, state.targets[NearbyTargetKind.CASE]),
                Triple(NearbyTargetKind.LEFT_BUD, leftBmp, state.targets[NearbyTargetKind.LEFT_BUD]),
                Triple(NearbyTargetKind.RIGHT_BUD, rightBmp, state.targets[NearbyTargetKind.RIGHT_BUD])
            )
            CouiCardSection(title = "Device Components") {
                rows.forEachIndexed { idx, (kind, bmp, readingOpt) ->
                    item {
                        val r = readingOpt ?: NearbyTargetReading(kind = kind)
                        val isSel = selectedTarget == kind
                        val acc = accentFor(r.proximity, r.isStale)
                        val rowProg by animateFloatAsState(r.signalLevel.coerceIn(0f, 1f), tween(180), label = "cosRow$idx")
                        val rHasSig = r.signalLevel > 0f && r.smoothedRssi != null

                        val isCaseRow = kind == NearbyTargetKind.CASE
                        val budTarget = when (kind) {
                            NearbyTargetKind.LEFT_BUD -> BudSoundTarget.LEFT
                            NearbyTargetKind.RIGHT_BUD -> BudSoundTarget.RIGHT
                            NearbyTargetKind.CASE -> null
                        }
                        val rowPlaying = if (isCaseRow) {
                            caseSoundState.isPlaying
                        } else {
                            budSoundState.isPlaying && (
                                budSoundState.activeTarget == budTarget ||
                                    budSoundState.activeTarget == BudSoundTarget.BOTH
                            )
                        }
                        val rowBusy = isCaseRow && caseSoundState.isBusy && !caseSoundState.isPlaying
                        val rowDimmed = !isCaseRow && budTarget != null && (
                            budSoundState.isTargetBlockedByInEar(budTarget) ||
                                !budSoundState.bluetoothAudioConnected
                        )

                        BasicComponent(
                            title = kind.label,
                            summary = buildString {
                                append(r.proximity.label)
                                if (rHasSig) {
                                    append(String.format(Locale.US, " · %.0f dBm", r.smoothedRssi))
                                }
                                if (r.isOutOfCase) append(" · Out of case")
                                r.msSinceLastPacket?.let {
                                    append(String.format(Locale.US, " · %.1fs ago", it / 1000f))
                                }
                            },
                            selected = isSel,
                            onClick = { selectedTarget = kind },
                            startAction = {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .background(colors.container4),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = kind.label,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.size(34.dp)
                                        )
                                    }
                                }
                            },
                            endActions = {
                                val btnBg = when {
                                    rowPlaying -> colors.error.copy(alpha = 0.16f)
                                    rowBusy -> colors.primary.copy(alpha = 0.16f)
                                    else -> colors.container8
                                }
                                val iconTint = when {
                                    rowPlaying -> colors.error
                                    rowBusy -> colors.primary
                                    rowDimmed -> colors.labelSecondary.copy(alpha = 0.45f)
                                    else -> colors.labelPrimary
                                }
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(btnBg)
                                        .clickable {
                                            if (isCaseRow) {
                                                if (caseSoundState.isPlaying || caseSoundState.isBusy) {
                                                    caseSoundPlayer.stopSound()
                                                } else {
                                                    budSoundPlayer.stop()
                                                    caseSoundPlayer.startSound(
                                                        preferredDevice = finder.latestDeviceFor(NearbyTargetKind.CASE),
                                                        preferredMac = r.matchedMac,
                                                        fmnaState = finder.latestFmnaStateFor(NearbyTargetKind.CASE)
                                                    )
                                                }
                                            } else if (budTarget != null) {
                                                if (rowPlaying) {
                                                    budSoundPlayer.stop()
                                                } else {
                                                    caseSoundPlayer.stopSound()
                                                    budSoundPlayer.toggle(budTarget)
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (rowBusy) {
                                        Canvas(modifier = Modifier.size(18.dp)) {
                                            drawArc(
                                                color = colors.primary.copy(alpha = 0.25f),
                                                startAngle = 0f,
                                                sweepAngle = 360f,
                                                useCenter = false,
                                                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                                            )
                                            drawArc(
                                                color = colors.primary,
                                                startAngle = pulse * 360f,
                                                sweepAngle = 110f,
                                                useCenter = false,
                                                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                                            )
                                        }
                                    } else {
                                        Icon(
                                            imageVector = if (rowPlaying) COUIIcons.Basic.Close else LocalIcons.current.SpeakerMax,
                                            contentDescription = if (rowPlaying) "Stop sound" else "Play sound on ${kind.label}",
                                            tint = iconTint,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            },
                            bottomAction = {
                                LinearProgressIndicator(
                                    progress = rowProg,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 6.dp),
                                    height = 5.dp,
                                    colors = ProgressIndicatorDefaults.progressIndicatorColors(
                                        foregroundColor = acc,
                                        backgroundColor = colors.container12
                                    )
                                )
                            }
                        )
                    }
                }
            }
        }

        // Compact live sound feedback / safety warning banner (shown only when active or warning)
        val soundBanner: Pair<String, Boolean>? = when {
            caseSoundState.errorMessage != null -> caseSoundState.errorMessage!! to true
            budSoundState.warningMessage != null -> budSoundState.warningMessage!! to true
            caseSoundState.isPlaying || caseSoundState.isBusy ||
                caseSoundState.phase == CaseSoundPhase.REJECTED ->
                caseSoundState.userMessage?.let { it to (caseSoundState.phase == CaseSoundPhase.REJECTED) }
            budSoundState.isPlaying ->
                budSoundState.statusMessage?.let { it to false }
            else -> null
        }
        if (soundBanner != null) {
            item(key = "sound_status_banner") {
                val (msg, isWarn) = soundBanner
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = if (isWarn) "Sound Notice" else "Playing Sound",
                            titleColor = BasicComponentDefaults.titleColor(
                                color = if (isWarn) colors.error else colors.primary
                            ),
                            summary = msg
                        )
                    }
                }
            }
        }
    }
}

/**
 * Native ColorOS 17 COUI screen for "Notify When Left Behind" (no Debug/Test section).
 */
@Composable
private fun ColorOsFindMyLeftBehindScreen(
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme
    val monitor = remember(context) {
        (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
            ?: me.kavishdevar.librepods.findmy.LeftBehindMonitor(context.applicationContext)
    }

    val uiState by monitor.state.collectAsState()
    var permTick by remember { mutableStateOf(0) }
    var showAddDialog by remember { mutableStateOf(false) }
    var editingZone by remember { mutableStateOf<me.kavishdevar.librepods.findmy.SafeZone?>(null) }
    var showBgRationale by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(monitor) { monitor.refreshKeyStatus() }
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

    val scanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }
    val fineLocLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permTick++
        if (granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !monitor.hasBackgroundLocationPermission()) {
            showBgRationale = true
        }
    }
    val bgLocLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }

    var addName by remember { mutableStateOf("Home") }
    var addRadius by remember { mutableStateOf(150f) }
    var addIncludeWifi by remember { mutableStateOf(true) }
    var editedRadius by remember(editingZone?.id) { mutableStateOf(editingZone?.radiusMeters ?: 150f) }

    CouiPage(
        title = "Notify When Left Behind",
        onBack = onClose,
        topBarStyle = CouiTopBarStyle.Large,
        overlays = {
            OverlayDialog(
                show = showBgRationale,
                title = "Background Location",
                summary = "Allow \"All the time\" location access so LibrePods can detect when you move away from your AirPods without continuous BLE scanning.",
                onDismissRequest = { showBgRationale = false }
            ) {
                DialogButtonBar(
                    negative = DialogButtonBarAction(
                        text = "Cancel",
                        onClick = { showBgRationale = false }
                    ),
                    positive = DialogButtonBarAction(
                        text = "Continue",
                        recommended = true,
                        onClick = {
                            showBgRationale = false
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                bgLocLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                            }
                        }
                    )
                )
            }

            OverlayDialog(
                show = showAddDialog,
                title = "Add Safe Zone",
                onDismissRequest = { showAddDialog = false }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    TextField(
                        value = addName,
                        onValueChange = { addName = it },
                        label = "Name",
                        singleLine = true,
                        backgroundMode = TextFieldMode.Rectangle,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Radius",
                                style = COUITheme.textStyles.bodyM,
                                color = colors.labelPrimary
                            )
                            Text(
                                text = "${addRadius.toInt()} m",
                                style = COUITheme.textStyles.bodyM,
                                fontWeight = FontWeight.Medium,
                                color = colors.labelPrimary
                            )
                        }
                        Slider(
                            value = addRadius,
                            onValueChange = { addRadius = it },
                            valueRange = 50f..500f,
                            steps = 8,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Include current Wi-Fi",
                            style = COUITheme.textStyles.bodyM,
                            color = colors.labelPrimary
                        )
                        Switch(
                            checked = addIncludeWifi,
                            onCheckedChange = { addIncludeWifi = it }
                        )
                    }
                    DialogButtonBar(
                        negative = DialogButtonBarAction(
                            text = "Cancel",
                            onClick = { showAddDialog = false }
                        ),
                        positive = DialogButtonBarAction(
                            text = "Save",
                            recommended = true,
                            onClick = {
                                showAddDialog = false
                                val chosenName = addName
                                val chosenRadius = addRadius
                                val chosenWifi = addIncludeWifi
                                scope.launch {
                                    val res = monitor.addCurrentLocationAsSafeZone(
                                        chosenName,
                                        chosenRadius,
                                        chosenWifi
                                    )
                                    statusNotice = res.fold(
                                        onSuccess = {
                                            me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                            "Added \"${it.name}\" (${it.radiusMeters.toInt()} m)"
                                        },
                                        onFailure = { "Could not get current location." }
                                    )
                                }
                            }
                        )
                    )
                }
            }

            OverlayDialog(
                show = editingZone != null,
                title = editingZone?.name ?: "Safe Zone",
                onDismissRequest = { editingZone = null }
            ) {
                val zone = editingZone
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Radius",
                                style = COUITheme.textStyles.bodyM,
                                color = colors.labelPrimary
                            )
                            Text(
                                text = "${editedRadius.toInt()} m",
                                style = COUITheme.textStyles.bodyM,
                                fontWeight = FontWeight.Medium,
                                color = colors.labelPrimary
                            )
                        }
                        Slider(
                            value = editedRadius,
                            onValueChange = { editedRadius = it },
                            valueRange = 50f..500f,
                            steps = 8,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    DialogButtonBar(
                        negative = DialogButtonBarAction(
                            text = "Remove",
                            onClick = {
                                if (zone != null) {
                                    monitor.removeSafeZone(zone.id)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                                editingZone = null
                            }
                        ),
                        positive = DialogButtonBarAction(
                            text = "Save",
                            recommended = true,
                            onClick = {
                                if (zone != null) {
                                    monitor.updateSafeZoneRadius(zone.id, editedRadius)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                                editingZone = null
                            }
                        )
                    )
                }
            }
        }
    ) {
        // Main Toggle & Alert Distance
        item(key = "lb_main") {
            val statusSummary = when (uiState.triggerStatus) {
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.DISABLED ->
                    "Alert when you leave your Charging Case or AirPods behind."
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.MISSING_KEYS ->
                    "Import Find My keys first to enable closed-case verification."
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.CONNECTED ->
                    "Connected • Anchor active"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.ARMED_EXIT_TRIGGER ->
                    "Armed (${uiState.exitRadiusMeters.toInt()} m radius)"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.VERIFYING_15S ->
                    "Verifying nearby…"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.SUPPRESSED_SAFE_ZONE ->
                    uiState.matchingSafeZoneName?.let { "Safe Zone: $it" } ?: "In Safe Zone"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.ALERTED ->
                    "Left behind alert sent"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.WAITING_FOR_ANCHOR ->
                    "Waiting for location anchor"
            }
            CouiCardSection(title = "Alerts") {
                item {
                    SwitchPreference(
                        title = "Notify When Left Behind",
                        summary = statusSummary,
                        checked = uiState.enabled,
                        enabled = true,
                        onCheckedChange = { enabled ->
                            monitor.setEnabled(enabled)
                            me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                        }
                    )
                }
                item {
                    SliderPreference(
                        title = "Alert Distance",
                        value = uiState.exitRadiusMeters,
                        onValueChange = { monitor.setExitRadiusMeters(it) },
                        onValueChangeFinished = { me.kavishdevar.librepods.utils.SettingsSavedToast.show(context) },
                        valueRange = me.kavishdevar.librepods.findmy.LeftBehindUiState.MIN_EXIT_RADIUS_METERS..
                            me.kavishdevar.librepods.findmy.LeftBehindUiState.MAX_EXIT_RADIUS_METERS,
                        valueText = "${uiState.exitRadiusMeters.toInt()} m",
                        enabled = true
                    )
                }
            }
        }

        // Permissions card (shown only when a required permission is missing)
        if (!hasScan || !hasNotif || !hasFineLoc || !hasBgLoc) {
            item(key = "lb_perms") {
                CouiCardSection(title = "Permissions Required") {
                    if (!hasScan) {
                        item {
                            BasicComponent(
                                title = "Allow Bluetooth Scan",
                                summary = "Required to verify if your AirPods are with you",
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                        scanLauncher.launch(Manifest.permission.BLUETOOTH_SCAN)
                                    }
                                }
                            )
                        }
                    }
                    if (!hasNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        item {
                            BasicComponent(
                                title = "Allow Notifications",
                                summary = "Required to show left-behind alerts",
                                onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                            )
                        }
                    }
                    if (!hasFineLoc) {
                        item {
                            BasicComponent(
                                title = "Allow Precise Location",
                                summary = "Required to detect when you leave your AirPods behind",
                                onClick = { fineLocLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) }
                            )
                        }
                    }
                    if (hasFineLoc && !hasBgLoc && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        item {
                            BasicComponent(
                                title = "Allow Background Location",
                                summary = "Allows exit detection while the screen is off",
                                onClick = { showBgRationale = true }
                            )
                        }
                    }
                }
            }
        }

        // Safe Zones
        item(key = "lb_zones") {
            CouiCardSection(title = "Safe Zones") {
                item {
                    BasicComponent(
                        title = "Add current location",
                        summary = statusNotice ?: "Suppress alerts at places like Home or Work",
                        onClick = {
                            addName = "Home"
                            addRadius = 150f
                            addIncludeWifi = true
                            showAddDialog = true
                        }
                    )
                }
                if (uiState.safeZones.isEmpty()) {
                    item {
                        BasicComponent(
                            title = "No Safe Zones",
                            summary = "Tap above to add your current location",
                            enabled = false
                        )
                    }
                } else {
                    uiState.safeZones.forEach { zone ->
                        item {
                            val sub = buildString {
                                append("${zone.radiusMeters.toInt()} m radius")
                                zone.wifiSsid?.let { append(" • Wi-Fi: $it") }
                            }
                            BasicComponent(
                                title = zone.name,
                                summary = sub,
                                onClick = {
                                    editedRadius = zone.radiusMeters
                                    editingZone = zone
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
