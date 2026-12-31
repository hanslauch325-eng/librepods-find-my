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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.debug.CaseLocationFetcher
import me.kavishdevar.librepods.debug.FindMyAutoRefresh
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.FindMyPython
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Location of the three AirPods parts: Case, Left, and Right bud.
 *
 * <p><b>Not a map view in the sense of map rendering.</b> The project has no map SDK
 * dependency, and adding one would be a separate decision (account, tiles, size).
 * This card displays what Apple provides: the last known point per part with timestamp
 * and accuracy. Tapping a row opens the point in the device's maps app.
 *
 * <p><b>Data comes from the vault, not the network.</b> Shows the last fetched state;
 * "Refresh" fetches again. This is intentionally separated: a fetch with no third-party
 * sighting returns nothing new, and the display should not go blank.
 */
@Composable
fun FindMyItemsCard(backdrop: Backdrop = rememberLayerBackdrop()) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }
    val account = remember(context) { FindMyKeyVault.forAccount(context) }
    val locations = remember(context) { FindMyKeyVault.forLocation(context) }
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<FindMyItem>>(emptyList()) }
    var hasKeys by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var autoEnabled by remember { mutableStateOf(FindMyAutoRefresh.isEnabled(context)) }
    var autoInfo by remember { mutableStateOf(FindMyAutoRefresh.lastRun(context)) }

    suspend fun reload() {
        val snapshot = withContext(Dispatchers.IO) { readItems(keys, locations) }
        items = snapshot.first
        hasKeys = snapshot.second
        autoInfo = FindMyAutoRefresh.lastRun(context)
        autoEnabled = FindMyAutoRefresh.isEnabled(context)
    }

    LaunchedEffect(keys, locations) { reload() }

    StyledList(
        title = "Find My",
        description = "Last known location of the Case, Left, and Right AirPod. " +
            "The points come from nearby Apple devices that detected the AirPods."
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!hasKeys) {
                    Text(
                        text = "No keys yet. Sign in under Settings -> " +
                            "\"iCloud Import (Debug)\" and fetch the beacons.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    return@item
                }

                items.forEach { item ->
                    FindMyItemRow(
                        item = item,
                        onClick = { item.open(context) }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StyledButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                status = "Refreshing…"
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
                        },
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (busy) "Running…" else "Refresh",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                status?.let {
                    Text(text = it, style = MaterialTheme.typography.bodySmall)
                }

                // Auto-refresh: WorkManager polls every 15 minutes even when the app is closed.
                // Uses `Switch` instead of `styledToggle` because this is a card rather than a
                // settings entry — and the switch sits right next to its label.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto refresh",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = autoInfo?.let { "every 15 min · last $it" }
                                ?: "every 15 min · not run yet",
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
            }
        }
    }
}

/** One row: name, last point, time. Tapping opens the maps app. */
@Composable
private fun FindMyItemRow(item: FindMyItem, onClick: () -> Unit) {
    val point = item.latest
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .clickable(enabled = point != null, onClick = onClick)
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(item.label, style = MaterialTheme.typography.titleSmall)
            Text(
                text = point?.let { ago(it.publishedAtEpochMs) } ?: "unknown",
                style = MaterialTheme.typography.labelMedium
            )
        }
        if (point == null) {
            Text(
                text = "no sighting saved yet",
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            Text(
                text = "%.6f, %.6f · ±%d m · confidence %d".format(
                    Locale.US, point.latitude, point.longitude, point.accuracy, point.confidence
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = SimpleDateFormat("dd.MM. HH:mm", Locale.US)
                    .format(Date(point.publishedAtEpochMs)),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

internal data class FindMyPoint(
    val publishedAtEpochMs: Long,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Int,
    val confidence: Int,
    val sourceLabel: String = "iCloud"
)

internal data class FindMyItem(val label: String, val record: String, val latest: FindMyPoint?) {
    fun open(context: android.content.Context) {
        val point = latest ?: return
        val uri = Uri.parse(
            "geo:${point.latitude},${point.longitude}?q=" +
                "${point.latitude},${point.longitude}(${Uri.encode(label)})"
        )
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    }
}

/** The three parts in fixed order, even if a record is (still) missing. */
private val RECORD_ORDER = listOf(
    "Case" to "Charging Case",
    "left" to "Left AirPod",
    "right" to "Right AirPod"
)

/**
 * Reads the vault and groups points by record.
 *
 * @return the rows and whether any keys are present at all
 */
internal fun readItems(keys: FindMyKeyVault, locations: FindMyKeyVault): Pair<List<FindMyItem>, Boolean> {
    val keysPayload = keys.load()
    val present = runCatching {
        val array = JSONObject(keysPayload!!).optJSONArray("beacons")
        (0 until (array?.length() ?: 0)).mapNotNull {
            array?.optJSONObject(it)?.optString("name")
        }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    val byRecord = runCatching {
        val payload = locations.load() ?: return@runCatching emptyMap<String, FindMyPoint>()
        val reports = JSONObject(payload).optJSONArray("reports") ?: return@runCatching emptyMap()
        buildMap {
            for (index in 0 until reports.length()) {
                val report = reports.optJSONObject(index) ?: continue
                val record = report.optString("record")
                if (record.isEmpty() || containsKey(record)) continue   // newest first
                put(
                    record,
                    FindMyPoint(
                        publishedAtEpochMs = report.optLong("publishedAt"),
                        latitude = report.optDouble("latitude"),
                        longitude = report.optDouble("longitude"),
                        accuracy = report.optInt("accuracy"),
                        confidence = report.optInt("confidence")
                    )
                )
            }
        }
    }.getOrDefault(emptyMap())

    val items = RECORD_ORDER.map { (record, label) ->
        FindMyItem(
            label = label,
            record = record,
            latest = byRecord[record].takeIf { present.contains(record) || byRecord.containsKey(record) }
        )
    }
    return items to (keysPayload != null && present.isNotEmpty())
}

internal fun ago(epochMs: Long): String {
    val minutes = (System.currentTimeMillis() - epochMs) / 60_000
    return when {
        minutes < 1 -> "Just now"
        minutes < 60 -> "${minutes}m ago"
        minutes < 48 * 60 -> "${minutes / 60}h ago"
        else -> "${minutes / (24 * 60)}d ago"
    }
}

internal fun summarize(report: String?): String? {
    if (report.isNullOrBlank()) return null
    val lines = report.lines().filter { it.isNotBlank() }
    val newest = lines.firstOrNull { it.startsWith("neuester:") }
    if (newest != null) return newest.replaceFirst("neuester:", "Latest:")
    val none = lines.firstOrNull { it.contains("kein Report im Fenster") }
    if (none != null) return "No sightings in the last 24h."
    val http = lines.firstOrNull { it.startsWith("HTTP") }
    return http ?: lines.lastOrNull()
}
