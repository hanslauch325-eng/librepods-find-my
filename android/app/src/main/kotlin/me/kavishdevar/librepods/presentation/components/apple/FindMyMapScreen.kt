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

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.debug.CaseLocationFetcher
import me.kavishdevar.librepods.debug.FindMyAutoRefresh
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.FindMyPython
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import me.kavishdevar.librepods.core.R as coreR
import me.kavishdevar.librepods.presentation.activities.ColorOsCard
import me.kavishdevar.librepods.presentation.activities.ColorOsGlassBackButton
import me.kavishdevar.librepods.presentation.activities.ColorOsToggleRow
import me.kavishdevar.librepods.presentation.activities.SectionHeader
import me.kavishdevar.librepods.presentation.activities.SubpageDivider
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.util.Locale

/**
 * Die Karte: Case, linker und rechter AirPod mit ihrem zuletzt bekannten Standort.
 *
 * <p><b>osmdroid, nicht Google Maps.</b> Der Foss-Build hat keine Play Services und keinen
 * API-Key; osmdroid bringt seine eigenen OpenStreetMap-Kacheln mit. Fuer „wo war das Case"
 * reicht das, und ein Tipp auf „Route" uebergibt die Navigation an Google Maps, wenn es
 * installiert ist - oder an eine beliebige Karten-App sonst.
 *
 * <p><b>Zwei Bedienelemente unter der Karte</b>, wie gewuenscht: die Automatik (alle 15 Minuten
 * im Hintergrund) und ein Sofort-Abruf. Ueber der Karte stehen die drei Geraete; ein Tipp auf
 * eines zeigt „Route", ein Tipp auf die Karte selbst blendet alles aus (Vollbild).
 */
@Composable
fun FindMyMapScreen(
    onClose: () -> Unit,
    onNeedsLogin: () -> Unit
) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }
    val account = remember(context) { FindMyKeyVault.forAccount(context) }
    val locations = remember(context) { FindMyKeyVault.forLocation(context) }
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<FindMyItem>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var autoEnabled by remember { mutableStateOf(FindMyAutoRefresh.isEnabled(context)) }
    var autoInfo by remember { mutableStateOf(FindMyAutoRefresh.lastRun(context)) }
    val detailsScroll = rememberScrollState()

    suspend fun reload() {
        val snapshot = withContext(Dispatchers.IO) { readItems(keys, locations) }
        items = snapshot.first
        autoInfo = FindMyAutoRefresh.lastRun(context)
        autoEnabled = FindMyAutoRefresh.isEnabled(context)
    }

    LaunchedEffect(keys, locations) { reload() }

    // osmdroid braucht Configuration.load und den User-Agent, sonst laedt Mapnik keine Kacheln.
    remember(context) {
        Configuration.getInstance().apply {
            load(context, context.getSharedPreferences("osmdroid", android.content.Context.MODE_PRIVATE))
            userAgentValue = "LibrePodsApp/" + context.packageName
        }
        true
    }

    // Die Punkte als Marker, die ausgewaehlten hervorgehoben.
    val points = items.mapNotNull { item -> item.latest?.let { item to it } }
    val isDark = isSystemInDarkTheme()
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en
    val bgColor = if (isDark) Color(0xFF000000) else Color(0xFFF5F5F7)
    val teal = Color(0xFF3D9EB0)
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val debugMode = LocalDebugMode.current

    // Photorealistic AirPods Pro 3 bitmaps for Case, Left AirPod, and Right AirPod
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
        items.firstOrNull { item ->
            val low = item.label.lowercase(Locale.ROOT)
            needles.any { low.contains(it) }
        }

    val caseItem = findComponent("case", "ladecase", "etui") ?: items.getOrNull(0)
    val leftItem = findComponent("left", "links", "linker") ?: items.getOrNull(1)
    val rightItem = findComponent("right", "rechts", "rechter") ?: items.getOrNull(2)

    fun triggerSyncNow() {
        if (busy) return
        scope.launch {
            busy = true
            status = loc("Synchronizing location…", "Standort wird synchronisiert…")
            val report = runCatching {
                val lines = StringBuilder()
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
                ).run(24) { line -> lines.append(line).append('\n') }
                lines.toString()
            }
            status = summarize(report.getOrNull() ?: report.exceptionOrNull()?.message)
            reload()
            busy = false
        }
    }

    if (expanded) {
        Box(modifier = Modifier.fillMaxSize().background(bgColor)) {
            OsmMap(
                points = points,
                selected = selected,
                onMapClick = { expanded = false },
                modifier = Modifier.fillMaxSize()
            )
            Box(modifier = Modifier.padding(top = statusTop + 10.dp, start = 16.dp)) {
                ColorOsGlassBackButton(isDark = isDark, onClick = { expanded = false })
            }
        }
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(detailsScroll)
                .padding(horizontal = 16.dp)
                .padding(top = statusTop + 68.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Find My",
                fontSize = 30.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )

            // 1. Native ColorOS 17 rounded Map card
            ColorOsCard {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                        .clip(RoundedCornerShape(20.dp))
                ) {
                    OsmMap(
                        points = points,
                        selected = selected,
                        onMapClick = { expanded = true },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (points.isEmpty()) {
                        Surface(
                            color = Color.Black.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(12.dp)
                        ) {
                            Text(
                                text = loc(
                                    "No sighting yet. Tap Synchronize below.",
                                    "Noch keine Sichtung. Unten auf Synchronisieren tippen."
                                ),
                                color = Color.White,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }

            // 2. Case, Left AirPod & Right AirPod cards with real AirPods Pro 3 artwork
            SectionHeader(loc("Devices", "Geräte"))
            ColorOsCard {
                val componentRows = listOf(
                    Triple(loc("Charging Case", "Ladecase"), caseBmp, caseItem),
                    Triple(loc("Left AirPod", "Linker AirPod"), leftBmp, leftItem),
                    Triple(loc("Right AirPod", "Rechter AirPod"), rightBmp, rightItem)
                )
                componentRows.forEachIndexed { idx, (title, bmp, item) ->
                    if (idx > 0) SubpageDivider()
                    val isSelected = item != null && selected == item.record
                    val latest = item?.latest
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (isSelected) teal.copy(alpha = 0.14f) else Color.Transparent)
                            .clickable(enabled = item != null) {
                                if (item != null) {
                                    selected = if (selected == item.record) null else item.record
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isDark) Color(0xFF262629) else Color(0xFFF2F2F7)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = title,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.size(38.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = title,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (latest != null) {
                                    val ageMin = ((System.currentTimeMillis() - latest.publishedAtEpochMs) / 60_000L).coerceAtLeast(0L)
                                    val ageText = when {
                                        ageMin < 1L -> loc("Just now", "Gerade eben")
                                        ageMin < 60L -> loc("${ageMin}m ago", "vor ${ageMin} Min.")
                                        else -> loc("${ageMin / 60}h ago", "vor ${ageMin / 60} Std.")
                                    }
                                    "$ageText • ${String.format(Locale.US, "%.4f, %.4f", latest.latitude, latest.longitude)}"
                                } else {
                                    loc("No location available yet", "Noch kein Standort verfügbar")
                                },
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (latest != null) {
                            Surface(
                                color = teal.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { navigate(context, latest.latitude, latest.longitude) }
                            ) {
                                Text(
                                    text = loc("Route", "Route"),
                                    color = teal,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 3. Synchronization: action button for Sync Now + toggle for Auto Sync every 15 min
            SectionHeader(loc("Synchronization", "Synchronisierung"))
            ColorOsCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !busy) { triggerSyncNow() }
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (busy) loc("Synchronizing…", "Synchronisiere…")
                            else loc("Synchronize location now", "Standort jetzt synchronisieren"),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (busy) MaterialTheme.colorScheme.onSurfaceVariant else teal
                        )
                        status?.let {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = it,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                SubpageDivider()
                ColorOsToggleRow(
                    title = loc("Synchronize automatically", "Automatisch synchronisieren"),
                    subtitle = autoInfo?.let {
                        loc("Updates every 15 min • $it", "Aktualisiert alle 15 Min. • $it")
                    } ?: loc("Updates every 15 minutes in background.", "Aktualisiert alle 15 Minuten im Hintergrund."),
                    checked = autoEnabled,
                    enabled = true,
                    isDark = isDark,
                    onCheckedChange = { enabled ->
                        autoEnabled = enabled
                        FindMyAutoRefresh.setEnabled(context, enabled)
                        autoInfo = FindMyAutoRefresh.lastRun(context)
                    }
                )
            }

            if (!account.exists()) {
                ColorOsCard {
                    Text(
                        text = loc(
                            "iCloud sign-in required for location sync. Tap to sign in.",
                            "Für den Abruf fehlt die iCloud-Anmeldung. Tippen zum Anmelden."
                        ),
                        fontSize = 14.sp,
                        color = teal,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onNeedsLogin)
                            .padding(horizontal = 18.dp, vertical = 16.dp)
                    )
                }
            }

            // Debug / Test tools (Owner Keep Alive Test, etc.) ONLY visible when LibrePods Debug Mode is ON
            if (debugMode) {
                OwnerDebugCard(backdrop = rememberLayerBackdrop())
            }
        }

        // Top scroll scrim + pinned ColorOS 17 glass Back button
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
        Box(modifier = Modifier.padding(top = statusTop + 10.dp, start = 16.dp)) {
            ColorOsGlassBackButton(isDark = isDark, onClick = onClose)
        }
    }
}

/** Die OpenStreetMap-Ansicht mit den Markern. */
@Composable
private fun OsmMap(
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

    // Marker neu setzen, wenn sich die Punkte oder die Auswahl aendern.
    val pinIcon = remember(context) { buildColorOsLocationMarker(context) }
    LaunchedEffect(points, selected) {
        mapView.overlays.clear()
        // Tap anywhere on the map to expand/collapse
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
                snippet = ago(point.publishedAtEpochMs)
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

                // Mindestabstand von ~800 m (0.008 Grad), damit die Karte bei nahe beieinander
                // liegenden Punkten (Case & Bud 60 m voneinander) nicht auf Max-Zoom stuft.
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

/** Crisp ColorOS 17 circular white badge with blue location teardrop pin & white center dot. */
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

/** Eine Zeile pro Geraet: Name, Zeit, Punkt. */
@Composable
private fun DeviceRow(item: FindMyItem, selected: Boolean, onClick: () -> Unit) {
    val point = item.latest
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainerLowest
            )
            .clickable(enabled = point != null, onClick = onClick)
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(item.label, style = MaterialTheme.typography.titleSmall)
            Text(
                text = point?.let { ago(it.publishedAtEpochMs) } ?: "unbekannt",
                style = MaterialTheme.typography.labelMedium
            )
        }
        if (point == null) {
            Text("noch keine Sichtung", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                text = "%.6f, %.6f · ±%d m".format(
                    Locale.US, point.latitude, point.longitude, point.accuracy
                ),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

/**
 * Uebergibt die Navigation an Google Maps - und wenn das fehlt, an irgendeine Karten-App.
 *
 * `google.navigation:` startet direkt die Navigation; `geo:` oeffnet nur die Karte an der
 * Stelle. Deshalb zuerst das spezifische Intent, dann der Rueckfall.
 */
private fun navigate(context: android.content.Context, latitude: Double, longitude: Double) {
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

