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

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        OsmMap(
            points = points,
            selected = selected,
            onMapClick = { expanded = !expanded },
            modifier = Modifier.fillMaxSize()
        )

        // Zurueck und Titel - im Vollbild ausgeblendet.
        if (!expanded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .clickable(onClick = onClose)
                ) {
                    Text("‹", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                Spacer(modifier = Modifier.height(0.dp))
                Text(
                    text = "Find My",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(start = 12.dp)
                )
            }
        }

        // Unterer Block: Geraete, Route, Schalter.
        if (!expanded) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * 0.65f)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .verticalScroll(detailsScroll)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (points.isEmpty()) {
                    Text(
                        text = "Noch keine Sichtung. Sobald ein fremdes Apple-Gerät die AirPods " +
                            "gesehen hat, erscheint hier ein Punkt.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                items.forEach { item ->
                    DeviceRow(
                        item = item,
                        selected = selected == item.record,
                        onClick = { selected = if (selected == item.record) null else item.record }
                    )
                }

                val chosen = items.firstOrNull { it.record == selected }?.latest
                if (chosen != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { navigate(context, chosen.latitude, chosen.longitude) }
                    ) {
                        Text(
                            text = "Route starten",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 14.dp)
                        )
                    }
                }

                // --- Bedienung unter der Karte -------------------------------------------
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Automatisch alle 15 min", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = autoInfo ?: "noch nicht gelaufen",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = autoEnabled,
                        onCheckedChange = { enabled ->
                            autoEnabled = enabled
                            FindMyAutoRefresh.setEnabled(context, enabled)
                            autoInfo = FindMyAutoRefresh.lastRun(context)
                        }
                    )
                }

                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(enabled = !busy) {
                            scope.launch {
                                busy = true
                                status = "Aktualisiere …"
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
                                            if (json?.optBoolean("ok") == true &&
                                                json.optBoolean("hasToken")
                                            ) {
                                                account.save(body)
                                                body
                                            } else {
                                                null
                                            }
                                        }
                                    ).run(24) { line -> lines.append(line).append('\n') }
                                    lines.toString()
                                }
                                status = summarize(report.getOrNull() ?: report.exceptionOrNull()?.message)
                                reload()
                                busy = false
                            }
                        }
                ) {
                    Text(
                        text = if (busy) "Läuft …" else "Jetzt aktualisieren",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 14.dp)
                    )
                }

                status?.let {
                    Text(text = it, style = MaterialTheme.typography.bodySmall)
                }

                OwnerDebugCard(backdrop = rememberLayerBackdrop())

                // Nur wenn wirklich etwas fehlt: zurueck zur Anmeldung.
                if (!account.exists()) {
                    Text(
                        text = "Für den Abruf fehlt die Anmeldung. Tippen, um sie nachzuholen.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onNeedsLogin)
                    )
                }
            }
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
    LaunchedEffect(points, selected) {
        mapView.overlays.clear()
        points.forEach { (item, point) ->
            val marker = Marker(mapView).apply {
                position = GeoPoint(point.latitude, point.longitude)
                title = item.label
                snippet = ago(point.publishedAtEpochMs)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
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

