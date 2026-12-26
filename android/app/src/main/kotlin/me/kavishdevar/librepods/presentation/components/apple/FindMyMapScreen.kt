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
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.data.app.ColorStyle
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.debug.CaseLocationFetcher
import me.kavishdevar.librepods.debug.FindMyAutoRefresh
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.FindMyPython
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledIconButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.utils.SettingsSavedToast
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.util.Locale

data class FindMyFocusTarget(
    val latitude: Double,
    val longitude: Double,
    val label: String = "Last seen",
    val triggerFetch: Boolean = false
)

@Composable
fun FindMyMapScreen(
    onClose: () -> Unit,
    onNeedsLogin: () -> Unit,
    initialFocus: FindMyFocusTarget? = null
) {
    val context = LocalContext.current
    val design = LocalDesign.current
    val isGlass = design.system == DesignSystem.Apple
    val hazeState = rememberHazeState()

    val keys = remember(context) { FindMyKeyVault(context) }
    val account = remember(context) { FindMyKeyVault.forAccount(context) }
    val locations = remember(context) { FindMyKeyVault.forLocation(context) }
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<FindMyItem>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var showNearby by remember { mutableStateOf(false) }
    var showLeftBehind by remember { mutableStateOf(false) }
    var showSignOut by remember { mutableStateOf(false) }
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

    LaunchedEffect(initialFocus) {
        if (initialFocus != null && initialFocus.triggerFetch && account.exists() && !busy) {
            busy = true
            status = "Refreshing location…"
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

    remember(context) {
        Configuration.getInstance().apply {
            load(context, context.getSharedPreferences("osmdroid", android.content.Context.MODE_PRIVATE))
            userAgentValue = "LibrePodsApp/" + context.packageName
        }
        true
    }

    val leftBehindMonitor = remember(context) {
        (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
    }
    val leftBehindState = leftBehindMonitor?.state?.collectAsState()?.value

    // Pick the newer report per component: iCloud Find My report vs local BLE/BT anchor.
    val mergedItems = remember(items, leftBehindState) {
        val anchor = leftBehindState?.lastSeenAnchor
        val sightings = leftBehindState?.targetSightings.orEmpty()
        items.map { item ->
            val kind = when (item.record.lowercase(Locale.ROOT)) {
                "left" -> me.kavishdevar.librepods.findmy.NearbyTargetKind.LEFT_BUD
                "right" -> me.kavishdevar.librepods.findmy.NearbyTargetKind.RIGHT_BUD
                else -> me.kavishdevar.librepods.findmy.NearbyTargetKind.CASE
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

    val points = remember(mergedItems) {
        mergedItems.mapNotNull { item -> item.latest?.let { item to it } }
    }

    if (showNearby) {
        val initialTarget = when (selected?.lowercase(Locale.ROOT)) {
            "left" -> me.kavishdevar.librepods.findmy.NearbyTargetKind.LEFT_BUD
            "right" -> me.kavishdevar.librepods.findmy.NearbyTargetKind.RIGHT_BUD
            else -> me.kavishdevar.librepods.findmy.NearbyTargetKind.CASE
        }
        FindMyNearbyScreen(
            initialTarget = initialTarget,
            onClose = { showNearby = false }
        )
        return
    }

    if (showLeftBehind) {
        FindMyLeftBehindScreen(
            onClose = { showLeftBehind = false }
        )
        return
    }

    if (showSignOut) {
        FindMySignOutScreen(
            onBack = { showSignOut = false },
            onSignedOut = {
                showSignOut = false
                onNeedsLogin()
            }
        )
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val peekHeightDp = 96.dp
        val halfHeightDp = (maxHeight * 0.56f).coerceAtLeast(peekHeightDp + 120.dp)
        val fullHeightDp = (maxHeight * 0.85f).coerceAtLeast(halfHeightDp + 40.dp)

        val peekPx = with(density) { peekHeightDp.toPx() }
        val halfPx = with(density) { halfHeightDp.toPx() }
        val fullPx = with(density) { fullHeightDp.toPx() }

        val sheetHeightPx = remember(maxHeight) { Animatable(halfPx) }

        fun snapSheet(velocityY: Float = 0f) {
            val cur = sheetHeightPx.value
            val target = when {
                // Fast downward flick -> collapse one step
                velocityY > 650f -> if (cur > (halfPx + fullPx) / 2f) halfPx else peekPx
                // Fast upward flick -> expand one step
                velocityY < -650f -> if (cur < (peekPx + halfPx) / 2f) halfPx else fullPx
                else -> {
                    val stops = listOf(peekPx, halfPx, fullPx)
                    stops.minByOrNull { kotlin.math.abs(it - cur) } ?: halfPx
                }
            }
            scope.launch {
                sheetHeightPx.animateTo(
                    targetValue = target,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )
            }
        }

        val sheetNestedScroll = remember(peekPx, halfPx, fullPx) {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    val dy = available.y
                    // Pulling UP (dy < 0): grow sheet toward fullPx before scrolling inner content
                    if (dy < 0f && sheetHeightPx.value < fullPx - 0.5f) {
                        val next = (sheetHeightPx.value - dy).coerceIn(peekPx, fullPx)
                        val consumedY = sheetHeightPx.value - next
                        scope.launch { sheetHeightPx.snapTo(next) }
                        return Offset(0f, consumedY)
                    }
                    // Pulling DOWN (dy > 0) while inner scroll is at top: shrink sheet
                    if (dy > 0f && detailsScroll.value == 0 && sheetHeightPx.value > peekPx + 0.5f) {
                        val next = (sheetHeightPx.value - dy).coerceIn(peekPx, fullPx)
                        val consumedY = sheetHeightPx.value - next
                        scope.launch { sheetHeightPx.snapTo(next) }
                        return Offset(0f, consumedY)
                    }
                    return Offset.Zero
                }

                override suspend fun onPreFling(available: Velocity): Velocity {
                    val inTransition = sheetHeightPx.value in (peekPx + 1f)..(fullPx - 1f)
                    if (inTransition || (detailsScroll.value == 0 && available.y > 400f)) {
                        snapSheet(available.y)
                        return available
                    }
                    return Velocity.Zero
                }
            }
        }

        val isCollapsed = sheetHeightPx.value <= peekPx + 24f

        OsmMap(
            points = points,
            selected = selected,
            initialFocus = initialFocus,
            onMapClick = {
                scope.launch {
                    val target = if (isCollapsed) halfPx else peekPx
                    sheetHeightPx.animateTo(
                        targetValue = target,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    )
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .hazeSource(hazeState)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StyledIconButton(
                hazeInput = HazeInput.Sources(hazeState),
                onClick = onClose
            ) {
                Icon(
                    imageVector = LocalIcons.current.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .then(
                        if (isGlass) Modifier.hazeBlur(input = HazeInput.Sources(hazeState))
                        else Modifier
                    )
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                            alpha = if (isGlass) 0.58f else 0.94f
                        )
                    )
            ) {
                Text(
                    text = "Find My",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                )
            }
        }

        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        val sheetBg = if (design.colorStyle == ColorStyle.Custom) {
            MaterialTheme.colorScheme.surface
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }
        val currentHeightDp = with(density) { sheetHeightPx.value.toDp() }
        val primarySummary = remember(mergedItems) {
            val top = mergedItems.firstOrNull { it.latest != null }
            if (top?.latest != null) {
                "${top.label} · ${ago(top.latest.publishedAtEpochMs)} · ${top.latest.sourceLabel}"
            } else {
                "AirPods"
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(currentHeightDp)
                .clip(sheetShape)
                .background(sheetBg)
                .navigationBarsPadding()
        ) {
            // Dedicated draggable header + pill (always responds to vertical drag or tap)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = rememberDraggableState { delta ->
                            val next = (sheetHeightPx.value - delta).coerceIn(peekPx, fullPx)
                            scope.launch { sheetHeightPx.snapTo(next) }
                        },
                        onDragStopped = { velocity -> snapSheet(velocity) }
                    )
                    .clickable {
                        scope.launch {
                            val target = if (isCollapsed) halfPx else peekPx
                            sheetHeightPx.animateTo(
                                targetValue = target,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                        }
                    }
                    .padding(top = 10.dp, bottom = if (isCollapsed) 14.dp else 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
                )
                if (isCollapsed) {
                    Text(
                        text = primarySummary,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 20.dp)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .nestedScroll(sheetNestedScroll)
                    .verticalScroll(detailsScroll)
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (points.isEmpty()) {
                    Text(
                        text = "No sightings yet. Once a nearby Apple device detects your AirPods, a location marker will appear here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }

                // Devices Section (matches native LibrePods StyledList card style)
                if (mergedItems.isNotEmpty()) {
                    StyledList(
                        title = "Devices",
                        key = mergedItems to selected,
                        surfaceColor = Color.Transparent
                    ) {
                        mergedItems.forEach { item ->
                            val point = item.latest
                            val subtitle = if (point == null) {
                                "No sighting yet"
                            } else {
                                "${ago(point.publishedAtEpochMs)} · ${point.sourceLabel} · " +
                                    "%.5f, %.5f".format(Locale.US, point.latitude, point.longitude)
                            }
                            styledListItem(
                                contentText = item.label,
                                supportingText = subtitle,
                                orientation = StyledListItemOrientation.Vertical,
                                enabled = point != null,
                                selected = selected == item.record,
                                onClick = { selected = if (selected == item.record) null else item.record }
                            )
                        }
                    }
                }

                val chosen = mergedItems.firstOrNull { it.record == selected }?.latest
                if (chosen != null) {
                    StyledButton(
                        onClick = { navigate(context, chosen.latitude, chosen.longitude) },
                        backdrop = rememberLayerBackdrop(),
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Start Route",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }

                // Nearby & Alerts Section (matches ColorOS layout; supports Material 3 & Liquid Glass)
                StyledList(
                    title = "Nearby & Alerts",
                    key = leftBehindState?.enabled,
                    surfaceColor = Color.Transparent
                ) {
                    styledListItem(
                        contentText = "Find Nearby",
                        supportingText = "Locate Charging Case & AirPods via Bluetooth signal",
                        orientation = StyledListItemOrientation.Vertical,
                        onClick = { showNearby = true }
                    )
                    styledListItem(
                        contentText = "Notify When Left Behind",
                        supportingText = if (leftBehindState?.enabled == true) "On" else "Off",
                        onClick = { showLeftBehind = true }
                    )
                }

                // Synchronization Section
                StyledList(
                    title = "Synchronization",
                    key = autoEnabled to autoInfo,
                    surfaceColor = Color.Transparent
                ) {
                    styledToggle(
                        label = "Auto-refresh every 15 min",
                        description = autoInfo ?: "Not run yet",
                        checked = autoEnabled,
                        onCheckedChange = { enabled ->
                            autoEnabled = enabled
                            FindMyAutoRefresh.setEnabled(context, enabled)
                            autoInfo = FindMyAutoRefresh.lastRun(context)
                            SettingsSavedToast.show(context)
                        }
                    )
                }

                StyledButton(
                    onClick = {
                        if (busy) return@StyledButton
                        scope.launch {
                            busy = true
                            status = null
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
                                            if (json?.optBoolean("ok") == true &&
                                                json.optBoolean("hasToken")
                                            ) {
                                                account.save(body)
                                                body
                                            } else {
                                                null
                                            }
                                        }
                                    ).run(24) { line ->
                                        lines.append(line).append('\n')
                                        if (line.startsWith("neuester:")) {
                                            newest = line.removePrefix("neuester:").trim()
                                        }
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
                    },
                    enabled = !busy,
                    backdrop = rememberLayerBackdrop(),
                    materialButtonStyle = MaterialButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (busy) "Refreshing…" else "Refresh location now",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }

                status?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }

                // iCloud Account Section
                StyledList(
                    title = "iCloud Account",
                    surfaceColor = Color.Transparent
                ) {
                    styledListItem(
                        contentText = "Sign Out of iCloud",
                        supportingText = "Forget stored Find My keys and sign out",
                        orientation = StyledListItemOrientation.Vertical,
                        onClick = { showSignOut = true }
                    )
                }

                // Owner Keep-Alive & BLE Case Battery diagnostics (Debug Mode only)
                if (LocalDebugMode.current) {
                    OwnerKeepAliveSection()
                }

                if (!account.exists()) {
                    Text(
                        text = "Sign-in required to fetch iCloud reports. Tap to sign in.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp)
                            .clickable(onClick = onNeedsLogin)
                    )
                }
            }
        }
    }
}

@Composable
private fun OsmMap(
    points: List<Pair<FindMyItem, FindMyPoint>>,
    selected: String?,
    initialFocus: FindMyFocusTarget?,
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
            controller.setZoom(if (initialFocus != null) 16.5 else 15.0)
            controller.setCenter(
                initialFocus?.takeIf { isValidMapCoordinate(it.latitude, it.longitude) }
                    ?.let { GeoPoint(it.latitude, it.longitude) }
                    ?: points.firstOrNull { isValidMapCoordinate(it.second.latitude, it.second.longitude) }
                        ?.second?.let { GeoPoint(it.latitude, it.longitude) }
                    ?: GeoPoint(51.163375, 10.447683)
            )
        }
    }

    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose { mapView.onPause() }
    }

    LaunchedEffect(points, selected, initialFocus) {
        mapView.overlays.clear()
        initialFocus?.takeIf { isValidMapCoordinate(it.latitude, it.longitude) }?.let { focus ->
            val focusMarker = Marker(mapView).apply {
                position = GeoPoint(focus.latitude, focus.longitude)
                title = focus.label
                snippet = "%.5f, %.5f".format(Locale.US, focus.latitude, focus.longitude)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                setOnMarkerClickListener { _, _ ->
                    onMapClick()
                    true
                }
            }
            mapView.overlays.add(focusMarker)
        }
        points.forEach { (item, point) ->
            if (!isValidMapCoordinate(point.latitude, point.longitude)) return@forEach
            val marker = Marker(mapView).apply {
                position = GeoPoint(point.latitude, point.longitude)
                title = item.label
                snippet = "${ago(point.publishedAtEpochMs)} · ${point.sourceLabel}"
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
                moveOsmMapSafely(mapView, selectedPoint.latitude, selectedPoint.longitude)
            }
        } else if (initialFocus != null) {
            moveOsmMapSafely(mapView, initialFocus.latitude, initialFocus.longitude, zoom = 16.5)
        } else if (points.isNotEmpty()) {
            fitOsmMapPoints(mapView, points.map { it.second })
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

internal fun isValidMapCoordinate(lat: Double, lon: Double): Boolean =
    lat.isFinite() && lon.isFinite() && lat in -85.0..85.0 && lon in -180.0..180.0

internal fun moveOsmMapSafely(mapView: MapView, lat: Double, lon: Double, zoom: Double? = null) {
    if (!isValidMapCoordinate(lat, lon)) return
    val target = GeoPoint(lat, lon)
    if (zoom != null && zoom.isFinite()) {
        mapView.controller.setZoom(zoom.coerceIn(4.0, 18.0))
    }
    if (mapView.isLaidOut && mapView.width > 0 && mapView.height > 0) {
        mapView.controller.animateTo(target)
    } else {
        mapView.controller.setCenter(target)
    }
}

/**
 * Centers and zooms an osmdroid MapView on [points] without calling MapView.zoomToBoundingBox().
 * osmdroid's zoomToBoundingBox() can enter an infinite main-thread loop inside
 * Projection.getCloserPixel() when called before layout or inside a LazyColumn.
 */
internal fun fitOsmMapPoints(mapView: MapView, points: List<FindMyPoint>) {
    val valid = points.filter { isValidMapCoordinate(it.latitude, it.longitude) }
    if (valid.isEmpty()) return

    val north = valid.maxOf { it.latitude }
    val south = valid.minOf { it.latitude }
    val east = valid.maxOf { it.longitude }
    val west = valid.minOf { it.longitude }
    val midLat = ((north + south) / 2.0).coerceIn(-85.0, 85.0)
    val midLon = ((east + west) / 2.0).coerceIn(-180.0, 180.0)
    val latSpan = (north - south).coerceAtLeast(0.0)
    val lonSpan = (east - west).coerceAtLeast(0.0)
    val cosLat = kotlin.math.cos(Math.toRadians(midLat)).coerceAtLeast(0.2)
    val effectiveSpan = maxOf(latSpan / cosLat, lonSpan)

    val targetZoom = if (effectiveSpan < 0.004) {
        15.5
    } else {
        (kotlin.math.ln(360.0 / (effectiveSpan * 1.6)) / kotlin.math.ln(2.0)).coerceIn(4.0, 16.5)
    }
    mapView.controller.setZoom(targetZoom)
    mapView.controller.setCenter(GeoPoint(midLat, midLon))
}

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
