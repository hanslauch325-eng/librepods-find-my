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

package me.kavishdevar.librepods.findmy

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.findmy.FindMyBeaconMatcher.toHexLower
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.services.LibrePodsService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Kern-Engine für „Notify When Left Behind“ (Benachrichtigung beim Zurücklassen) in der
 * normalen LibrePods-App:
 *
 * 1. Persistenter Last-Seen-Anker (`lastSeenTimestamp`, `lastSeenLocation`, optionales WLAN,
 *    `lastKnownBudState`) bei aktiver Bluetooth/AAP-Verbindung sowie bei Find-My-(`0x12`/`0xFCB2`)
 *    oder Continuity-(`0x07`)-Treffern.
 * 2. Akkuschonender Exit-Trigger über [LocationManager] (kein Google Play Services, kein
 *    Dauer-BLE-Scan) mit 120–150 m Radius um `lastSeenLocation`.
 * 3. Bei Exit-Trigger einmaliger 15-Sekunden-Ratchet-Verifikations-Scan (`SCAN_MODE_LOW_LATENCY`
 *    + `PARTIAL_WAKE_LOCK`), der [FindMyBeaconMatcher] wiederverwendet.
 * 4. Safe-Zone-Prüfung (GPS-Radius + optional WLAN-SSID), High-Priority-Notification mit
 *    Anti-Spam-Flag und Direkt-Aktionen („Auf Karte zeigen“ & „Diesen Ort ignorieren“).
 */
class LeftBehindMonitor(context: Context) {

    companion object {
        private const val TAG = "LeftBehindMonitor"

        const val NOTIFICATION_CHANNEL_ID = "left_behind_alert"
        const val NOTIFICATION_ID = 4107

        const val EXTRA_OPEN_FIND_MY = "librepods_open_find_my"
        const val EXTRA_FOCUS_LAT = "librepods_focus_lat"
        const val EXTRA_FOCUS_LNG = "librepods_focus_lng"
        const val EXTRA_FOCUS_LABEL = "librepods_focus_label"
        const val EXTRA_TRIGGER_FETCH = "librepods_trigger_fetch"

        private const val VERIFY_SCAN_DURATION_MS = 15_000L
        private const val WAKELOCK_TIMEOUT_MS = 22_000L
        private const val ANCHOR_REFRESH_MIN_INTERVAL_MS = 45_000L
        private const val LOCATION_UPDATE_INTERVAL_MS = 15_000L
        private const val LOCATION_MIN_DISTANCE_M = 20f
        private const val FRESH_LOCATION_MAX_AGE_MS = 2 * 60_000L
    }

    private val appContext = context.applicationContext
    private val store = LeftBehindStore(appContext)
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val locationExecutor = Executors.newSingleThreadExecutor()

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<LeftBehindUiState> = _state.asStateFlow()

    @Volatile
    private var isConnectedNow: Boolean = false
    @Volatile
    private var lastAnchorRefreshElapsedMs: Long = 0L
    @Volatile
    private var exitTriggerArmed: Boolean = false

    private var verifyJob: Job? = null
    private var connectedRefreshJob: Job? = null

    private val exitLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            handleExitTriggerLocationUpdate(location)
        }

        @Deprecated("Deprecated in Android API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    init {
        ensureNotificationChannel()
    }

    private fun loadInitialState(): LeftBehindUiState {
        val enabled = store.isEnabled()
        val records = FindMyBeaconMatcher.loadParsedRecords(appContext)
        val hasKeys = records.isNotEmpty()
        val anchor = store.loadAnchor()
        val zones = store.loadSafeZones()
        val notified = store.isNotifiedForCurrentSeparation()
        val matchingZone = findMatchingSafeZone(anchor?.location, anchor?.wifiSsid, zones)
        val status = computeTriggerStatus(
            enabled = enabled,
            hasKeys = hasKeys,
            isConnected = false,
            isScanning = false,
            armed = false,
            notified = notified,
            matchingSafeZone = matchingZone,
            anchor = anchor
        )
        return LeftBehindUiState(
            enabled = enabled,
            hasBeaconKeys = hasKeys,
            availableBeaconKinds = records.map { it.kind }.toSet(),
            exitRadiusMeters = store.getExitRadiusMeters(),
            triggerStatus = status,
            isConnected = false,
            notifiedForCurrentSeparation = notified,
            lastSeenAnchor = anchor,
            targetSightings = store.loadTargetSightings(),
            safeZones = zones,
            matchingSafeZoneName = matchingZone?.name,
            lastScanOutcome = store.loadLastOutcome()
        )
    }

    fun ensureNotificationChannel() {
        val nm = notificationManager ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Zurücklass-Warnungen",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Benachrichtigungen, wenn AirPods oder das Ladecase zurückgelassen wurden"
            enableVibration(true)
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }

    fun refreshKeyStatus() {
        scope.launch(Dispatchers.Default) {
            val records = FindMyBeaconMatcher.loadParsedRecords(appContext)
            val hasKeys = records.isNotEmpty()
            val kinds = records.map { it.kind }.toSet()
            withContext(Dispatchers.Main.immediate) {
                _state.value = _state.value.copy(
                    hasBeaconKeys = hasKeys,
                    availableBeaconKinds = kinds
                )
                recomputeAndSyncTrigger()
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        store.setEnabled(enabled)
        _state.value = _state.value.copy(enabled = enabled)
        if (!enabled) {
            disarmExitTrigger()
            verifyJob?.cancel()
            verifyJob = null
            cancelAlertNotification()
        } else {
            refreshKeyStatus()
            if (isConnectedNow) {
                scope.launch { captureAnchorNow(source = "Aktiviert (verbunden)", force = true) }
            } else {
                recomputeAndSyncTrigger()
            }
        }
        recomputeStatusOnly()
    }

    fun setExitRadiusMeters(radiusMeters: Float) {
        val clamped = radiusMeters.coerceIn(
            LeftBehindUiState.MIN_EXIT_RADIUS_METERS,
            LeftBehindUiState.MAX_EXIT_RADIUS_METERS
        )
        store.setExitRadiusMeters(clamped)
        _state.value = _state.value.copy(exitRadiusMeters = clamped)
        if (exitTriggerArmed) {
            rearmExitTrigger()
        }
    }

    // ── Service-Lifecycle & Geräte-Events ─────────────────────────────────────────

    /** Wird beim Start von [LibrePodsService] aufgerufen, um persistierten Zustand fortzusetzen. */
    fun onServiceStarted(currentlyConnectedDevice: AppleDevice?) {
        ensureNotificationChannel()
        refreshKeyStatus()
        if (currentlyConnectedDevice != null &&
            currentlyConnectedDevice.connectionState.value == ConnectionState.CONNECTED
        ) {
            onDeviceConnected(currentlyConnectedDevice)
        } else {
            isConnectedNow = false
            recomputeAndSyncTrigger()
        }
    }

    fun onServiceDestroyed() {
        disarmExitTrigger()
        connectedRefreshJob?.cancel()
        connectedRefreshJob = null
        verifyJob?.cancel()
        verifyJob = null
    }

    fun onDeviceConnected(device: AppleDevice) {
        isConnectedNow = true
        disarmExitTrigger()
        verifyJob?.cancel()
        verifyJob = null

        // Anti-Spam-Flag & aktive Warnung zurücksetzen
        if (store.isNotifiedForCurrentSeparation()) {
            store.setNotifiedForCurrentSeparation(false)
        }
        cancelAlertNotification()

        _state.value = _state.value.copy(
            isConnected = true,
            notifiedForCurrentSeparation = false,
            lastDistanceMeters = 0f
        )

        val budState = readBudState(device)
        val deviceName = deviceNameOf(device)
        scope.launch {
            captureAnchorNow(
                source = "Bluetooth verbunden",
                budStateOverride = budState,
                deviceNameOverride = deviceName,
                force = true
            )
            recomputeStatusOnly()
        }

        // Während aktiver Verbindung Anker sanft mitführen (kein BLE-Scan, nur alle 90s Last-Known-Fix)
        connectedRefreshJob?.cancel()
        connectedRefreshJob = scope.launch {
            while (isActive && isConnectedNow) {
                delay(90_000L)
                if (!isConnectedNow) break
                val active = activeAppleDevice()
                if (active != null && active.connectionState.value == ConnectionState.CONNECTED) {
                    captureAnchorNow(
                        source = "Aktiv verbunden",
                        budStateOverride = readBudState(active),
                        deviceNameOverride = deviceNameOf(active),
                        force = false
                    )
                }
            }
        }
    }

    fun onBudStateUpdated(device: AppleDevice) {
        if (device.connectionState.value != ConnectionState.CONNECTED) return
        val newBuds = readBudState(device)
        val prev = _state.value.lastSeenAnchor
        if (prev != null &&
            prev.budState.leftOutOfCase == newBuds.leftOutOfCase &&
            prev.budState.rightOutOfCase == newBuds.rightOutOfCase
        ) {
            return
        }
        val updated = (prev ?: LastSeenAnchor(
            timestampMs = System.currentTimeMillis(),
            location = null,
            wifiSsid = readCurrentWifiSsid(),
            budState = newBuds,
            deviceName = deviceNameOf(device),
            source = "AAP Bud-Status"
        )).copy(
            timestampMs = System.currentTimeMillis(),
            budState = newBuds,
            deviceName = deviceNameOf(device) ?: prev?.deviceName
        )
        persistAnchor(updated)
    }

    fun onDeviceDisconnected(device: AppleDevice?) {
        // Prüfen, ob noch ein anderes Apple-Gerät verbunden ist
        val stillConnected = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?.any { it !== device && it.connectionState.value == ConnectionState.CONNECTED } == true
        if (stillConnected) return

        isConnectedNow = false
        connectedRefreshJob?.cancel()
        connectedRefreshJob = null

        _state.value = _state.value.copy(isConnected = false)

        val budState = device
            ?.takeIf { it.state.value.componentState.isNotEmpty() }
            ?.let(::readBudState)
            ?: _state.value.lastSeenAnchor?.budState
            ?: BudPresenceState()
        val devName = device?.let(::deviceNameOf) ?: _state.value.lastSeenAnchor?.deviceName

        scope.launch {
            // Letzten Standort direkt beim Trennen festhalten
            captureAnchorNow(
                source = "Bluetooth getrennt",
                budStateOverride = budState,
                deviceNameOverride = devName,
                force = true
            )
            recomputeAndSyncTrigger()
        }
    }

    /**
     * Wird von [NearbyFinder] oder Continuity (`0x07`) bei jedem verifizierten BLE-Treffer aufgerufen,
     * um den Last-Seen-Anker aktuell zu halten und das Anti-Spam-Flag zurückzusetzen.
     */
    fun onBleTargetSeen(kind: NearbyTargetKind, sourceLabel: String) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (store.isNotifiedForCurrentSeparation()) {
            store.setNotifiedForCurrentSeparation(false)
            _state.value = _state.value.copy(notifiedForCurrentSeparation = false)
            cancelAlertNotification()
        }
        if (nowElapsed - lastAnchorRefreshElapsedMs < ANCHOR_REFRESH_MIN_INTERVAL_MS) return
        scope.launch {
            captureAnchorNow(
                source = "BLE $sourceLabel (${kind.label})",
                sightingKindsOverride = setOf(kind),
                force = false
            )
            if (!isConnectedNow && _state.value.enabled) {
                recomputeAndSyncTrigger()
            }
        }
    }

    // ── Safe Zones ────────────────────────────────────────────────────────────────

    fun addSafeZone(
        name: String,
        latitude: Double,
        longitude: Double,
        radiusMeters: Float = 150f,
        wifiSsid: String? = null
    ): SafeZone {
        val zone = SafeZone(
            name = name.trim().ifBlank { "Safe Zone" },
            latitude = latitude,
            longitude = longitude,
            radiusMeters = radiusMeters.coerceIn(50f, 1000f),
            wifiSsid = wifiSsid?.trim()?.takeIf { it.isNotBlank() }
        )
        val next = _state.value.safeZones + zone
        store.saveSafeZones(next)
        _state.value = _state.value.copy(safeZones = next)
        recomputeStatusOnly()
        return zone
    }

    suspend fun addCurrentLocationAsSafeZone(
        name: String,
        radiusMeters: Float = 150f,
        includeWifi: Boolean = true
    ): Result<SafeZone> {
        val loc = fetchBestLocation(allowActiveFix = true)
            ?: _state.value.lastSeenAnchor?.location
            ?: return Result.failure(IllegalStateException("Kein aktueller Standort verfügbar. Bitte Standortberechtigung und GPS prüfen."))
        val wifi = if (includeWifi) readCurrentWifiSsid() else null
        val zone = addSafeZone(
            name = name,
            latitude = loc.latitude,
            longitude = loc.longitude,
            radiusMeters = radiusMeters,
            wifiSsid = wifi
        )
        return Result.success(zone)
    }

    /** Wird vom Notification-Button „Diesen Ort ignorieren“ aufgerufen. */
    fun ignoreLastSeenLocationAsSafeZone(): SafeZone? {
        val anchor = _state.value.lastSeenAnchor ?: store.loadAnchor() ?: return null
        val loc = anchor.location ?: return null
        val existing = findMatchingSafeZone(loc, anchor.wifiSsid, _state.value.safeZones)
        cancelAlertNotification()
        if (existing != null) return existing
        val defaultName = buildString {
            append("Ignorierter Ort")
            anchor.wifiSsid?.takeIf { it.isNotBlank() }?.let { append(" ($it)") }
        }
        return addSafeZone(
            name = defaultName,
            latitude = loc.latitude,
            longitude = loc.longitude,
            radiusMeters = 150f,
            wifiSsid = anchor.wifiSsid
        )
    }

    fun updateSafeZoneRadius(zoneId: String, radiusMeters: Float) {
        val clamped = radiusMeters.coerceIn(50f, 1000f)
        val next = _state.value.safeZones.map {
            if (it.id == zoneId) it.copy(radiusMeters = clamped) else it
        }
        store.saveSafeZones(next)
        _state.value = _state.value.copy(safeZones = next)
        recomputeStatusOnly()
    }

    fun removeSafeZone(zoneId: String) {
        val next = _state.value.safeZones.filterNot { it.id == zoneId }
        store.saveSafeZones(next)
        _state.value = _state.value.copy(safeZones = next)
        recomputeStatusOnly()
    }

    // ── Debug / Test-Simulation ───────────────────────────────────────────────────

    /**
     * Startet sofort den echten 15-Sekunden-Ratchet-Verifikations-Scan am Schreibtisch,
     * wertet Case-/Bud-Treffer, Safe Zones und Benachrichtigung aus.
     */
    fun simulateExitTriggerNow() {
        if (verifyJob?.isActive == true) return
        scope.launch {
            // Falls noch kein Anker vorliegt, aktuellen Standort als Test-Anker sichern
            if (_state.value.lastSeenAnchor?.location == null) {
                captureAnchorNow(source = "Test-Simulation", force = true)
            }
            runVerificationScan(simulated = true)
        }
    }

    fun resetAntiSpamForTest() {
        store.setNotifiedForCurrentSeparation(false)
        _state.value = _state.value.copy(notifiedForCurrentSeparation = false)
        cancelAlertNotification()
        recomputeStatusOnly()
    }

    // ── Exit-Trigger (LocationManager, ohne Play Services, kein Dauer-BLE-Scan) ──

    private fun recomputeAndSyncTrigger() {
        val st = _state.value
        val shouldArm = st.enabled &&
            st.hasBeaconKeys &&
            !isConnectedNow &&
            !st.notifiedForCurrentSeparation &&
            st.lastSeenAnchor?.location != null &&
            verifyJob?.isActive != true

        if (shouldArm) {
            if (!exitTriggerArmed) {
                armExitTrigger()
            }
        } else {
            if (exitTriggerArmed) {
                disarmExitTrigger()
            }
        }
        recomputeStatusOnly()
    }

    @SuppressLint("MissingPermission")
    private fun armExitTrigger() {
        val lm = locationManager ?: return
        if (!hasLocationPermission()) {
            Log.w(TAG, "Kann Exit-Trigger nicht aktivieren: Standortberechtigung fehlt")
            _state.value = _state.value.copy(
                triggerDetail = "Standortberechtigung fehlt für Exit-Trigger"
            )
            return
        }
        val anchor = _state.value.lastSeenAnchor?.location ?: return

        disarmExitTrigger()

        var registeredAny = false
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                lm.allProviders.contains(LocationManager.FUSED_PROVIDER)
            ) {
                add(LocationManager.FUSED_PROVIDER)
            }
            if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
            if (lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) {
                add(LocationManager.PASSIVE_PROVIDER)
            }
        }

        for (provider in providers) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    provider == LocationManager.FUSED_PROVIDER
                ) {
                    val req = LocationRequest.Builder(LOCATION_UPDATE_INTERVAL_MS)
                        .setQuality(LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                        .setMinUpdateDistanceMeters(LOCATION_MIN_DISTANCE_M)
                        .build()
                    lm.requestLocationUpdates(provider, req, locationExecutor, exitLocationListener)
                } else {
                    lm.requestLocationUpdates(
                        provider,
                        LOCATION_UPDATE_INTERVAL_MS,
                        LOCATION_MIN_DISTANCE_M,
                        exitLocationListener,
                        Looper.getMainLooper()
                    )
                }
                registeredAny = true
            }.onFailure {
                Log.w(TAG, "LocationManager provider $provider nicht registrierbar: ${it.message}")
            }
        }

        exitTriggerArmed = registeredAny
        val radius = _state.value.exitRadiusMeters.toInt()
        Log.i(
            TAG,
            "Exit-Trigger aktiviert=$registeredAny (Radius ${radius}m um %.5f, %.5f, Provider=$providers)"
                .format(Locale.US, anchor.latitude, anchor.longitude)
        )
        _state.value = _state.value.copy(
            triggerDetail = if (registeredAny) {
                "Aktiv (${radius} m Radius um Anker)"
            } else {
                "Kein aktiver Standort-Provider verfügbar"
            }
        )
    }

    private fun rearmExitTrigger() {
        disarmExitTrigger()
        armExitTrigger()
        recomputeStatusOnly()
    }

    private fun disarmExitTrigger() {
        if (exitTriggerArmed) {
            runCatching { locationManager?.removeUpdates(exitLocationListener) }
            exitTriggerArmed = false
            Log.i(TAG, "Exit-Trigger abgemeldet")
        }
    }

    private fun handleExitTriggerLocationUpdate(location: Location) {
        if (!exitTriggerArmed || isConnectedNow || !_state.value.enabled) return
        val anchorLoc = _state.value.lastSeenAnchor?.location ?: return
        val radius = _state.value.exitRadiusMeters
        val dist = anchorLoc.distanceToMeters(location.latitude, location.longitude)
        _state.value = _state.value.copy(lastDistanceMeters = dist)

        // Schutz gegen ungenaue Funkzellen-Sprünge
        if (location.hasAccuracy() && location.accuracy > 120f && (dist - location.accuracy) < radius * 0.5f) {
            return
        }

        if (dist >= radius) {
            Log.i(TAG, "Exit-Trigger ausgelöst! Distanz=${dist.toInt()}m >= ${radius.toInt()}m")
            disarmExitTrigger()
            scope.launch {
                runVerificationScan(simulated = false, triggerLocation = location)
            }
        }
    }

    // ── 15-Sekunden-Ratchet-Verifikations-Scan ────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun runVerificationScan(simulated: Boolean, triggerLocation: Location? = null) {
        verifyJob?.cancel()
        verifyJob = scope.launch {
            val wakeLock = runCatching {
                powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "librepods:LeftBehindScan")
                    ?.apply { setReferenceCounted(false); acquire(WAKELOCK_TIMEOUT_MS) }
            }.getOrNull()

            try {
                // 1) Prüfen, ob BeaconStore-Keys importiert sind (ohne Keys keine Fehlalarme!)
                val table = withContext(Dispatchers.Default) {
                    FindMyBeaconMatcher.loadAndDeriveTable(
                        context = appContext,
                        nowEpochMs = System.currentTimeMillis(),
                        forceFresh = true
                    )
                }

                if (!table.hasKeys) {
                    val outcome = LeftBehindScanOutcome(
                        timestampMs = System.currentTimeMillis(),
                        simulated = simulated,
                        expectedTargets = emptySet(),
                        matchedTargets = emptySet(),
                        missingTargets = emptySet(),
                        matchedDetails = emptyMap(),
                        suppressedBySafeZone = null,
                        alerted = false,
                        summary = "Abgebrochen: Keine BeaconStore-Keys importiert. Ohne Keys ist keine zuverlässige Erkennung geschlossener Cases möglich."
                    )
                    store.saveLastOutcome(outcome)
                    _state.value = _state.value.copy(
                        hasBeaconKeys = false,
                        availableBeaconKinds = emptySet(),
                        isScanningNow = false,
                        scanSecondsRemaining = 0,
                        lastScanOutcome = outcome,
                        triggerDetail = "BeaconStore-Keys erforderlich"
                    )
                    recomputeStatusOnly()
                    return@launch
                }

                // Falls während echter Trennung doch wieder verbunden -> abbrechen
                if (!simulated && isConnectedNow) {
                    recomputeStatusOnly()
                    return@launch
                }

                val anchor = _state.value.lastSeenAnchor
                val activeDev = activeAppleDevice()
                val budState = if (
                    activeDev != null &&
                    activeDev.connectionState.value == ConnectionState.CONNECTED &&
                    activeDev.state.value.componentState.isNotEmpty()
                ) {
                    readBudState(activeDev)
                } else {
                    anchor?.budState ?: BudPresenceState()
                }

                // Erwartete Ziele bestimmen:
                // - Das Case wird immer geprüft (sofern Case-Key vorhanden).
                // - Linker/rechter Bud werden NUR dann separat verlangt, wenn sie laut letztem
                //   Bud-Status außerhalb des Cases waren (oder kein Case-Key existiert).
                //   Liegen die Buds im geschlossenen Case, deckt der Case-Treffer sie ab und
                //   verhindert Fehlalarme für schlafende Buds im Case!
                val hasCaseKey = NearbyTargetKind.CASE in table.targetKinds
                val expectedTargets = buildSet {
                    if (hasCaseKey || table.targetKinds.isEmpty()) {
                        add(NearbyTargetKind.CASE)
                    }
                    if (budState.leftOutOfCase || (!hasCaseKey && NearbyTargetKind.LEFT_BUD in table.targetKinds)) {
                        add(NearbyTargetKind.LEFT_BUD)
                    }
                    if (budState.rightOutOfCase || (!hasCaseKey && NearbyTargetKind.RIGHT_BUD in table.targetKinds)) {
                        add(NearbyTargetKind.RIGHT_BUD)
                    }
                }

                val adapter = bluetoothManager?.adapter
                val scanner = adapter?.bluetoothLeScanner
                if (adapter == null || !adapter.isEnabled || scanner == null || !hasScanPermission()) {
                    val reason = when {
                        !hasScanPermission() -> "BLUETOOTH_SCAN-Berechtigung fehlt"
                        adapter == null || !adapter.isEnabled -> "Bluetooth ist deaktiviert"
                        else -> "BLE-Scanner nicht verfügbar"
                    }
                    val outcome = LeftBehindScanOutcome(
                        timestampMs = System.currentTimeMillis(),
                        simulated = simulated,
                        expectedTargets = expectedTargets,
                        matchedTargets = emptySet(),
                        missingTargets = expectedTargets,
                        matchedDetails = emptyMap(),
                        suppressedBySafeZone = null,
                        alerted = false,
                        summary = "Verifikations-Scan nicht möglich: $reason"
                    )
                    store.saveLastOutcome(outcome)
                    _state.value = _state.value.copy(
                        isScanningNow = false,
                        scanSecondsRemaining = 0,
                        lastScanOutcome = outcome,
                        triggerDetail = reason
                    )
                    recomputeStatusOnly()
                    return@launch
                }

                _state.value = _state.value.copy(
                    hasBeaconKeys = true,
                    availableBeaconKinds = table.targetKinds,
                    isScanningNow = true,
                    scanSecondsRemaining = (VERIFY_SCAN_DURATION_MS / 1000L).toInt(),
                    triggerStatus = LeftBehindTriggerStatus.VERIFYING_15S,
                    triggerDetail = "15s-Ratchet-Scan (${table.byMac.size} Ziel-MACs) …"
                )

                val matchedTargets = ConcurrentHashMap.newKeySet<NearbyTargetKind>()
                val matchedDetails = ConcurrentHashMap<NearbyTargetKind, String>()
                val wideChecked = ConcurrentHashMap<String, Boolean>()
                val rpaCache = ConcurrentHashMap<String, Boolean>()
                val allFoundSignal = CompletableDeferred<Unit>()

                fun markMatched(kind: NearbyTargetKind, detail: String) {
                    matchedTargets.add(kind)
                    matchedDetails.putIfAbsent(kind, detail)
                    Log.i(TAG, "15s-Scan Treffer: $kind ($detail)")
                    if (expectedTargets.all { it in matchedTargets } && !allFoundSignal.isCompleted) {
                        allFoundSignal.complete(Unit)
                    }
                }

                // Aktive Verbindung zählt im Echtbetrieb als Treffer (in der Simulation scannen wir echt per BLE!)
                if (!simulated) {
                    val active = activeAppleDevice()
                    if (active != null && active.connectionState.value == ConnectionState.CONNECTED) {
                        expectedTargets.forEach { markMatched(it, "Aktiv verbunden") }
                    }
                }

                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        processVerificationPacket(
                            result = result,
                            table = table,
                            matchedTargets = matchedTargets,
                            wideChecked = wideChecked,
                            rpaCache = rpaCache,
                            onMatch = ::markMatched
                        )
                    }

                    override fun onBatchScanResults(results: MutableList<ScanResult>) {
                        results.forEach { onScanResult(0, it) }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        Log.e(TAG, "15s-Verifikations-Scan fehlgeschlagen: code=$errorCode")
                    }
                }

                val filters = FindMyBeaconMatcher.buildScanFilters()
                val settings = FindMyBeaconMatcher.buildLowLatencyScanSettings()

                try {
                    scanner.startScan(filters, settings, callback)
                    Log.i(
                        TAG,
                        "15s-Ratchet-Verifikations-Scan gestartet (simulated=$simulated, expected=$expectedTargets, macs=${table.byMac.size})"
                    )

                    val startElapsed = SystemClock.elapsedRealtime()
                    while (isActive) {
                        val elapsed = SystemClock.elapsedRealtime() - startElapsed
                        val remainingMs = (VERIFY_SCAN_DURATION_MS - elapsed).coerceAtLeast(0L)
                        _state.value = _state.value.copy(
                            scanSecondsRemaining = ((remainingMs + 999L) / 1000L).toInt()
                        )
                        if (remainingMs <= 0L) break
                        // Wenn alle erwarteten Teile gefunden wurden, nach kurzem Feedback sauber beenden
                        if (allFoundSignal.isCompleted && elapsed >= 2_500L) break
                        delay(400L)
                    }
                } finally {
                    runCatching { scanner.stopScan(callback) }
                }

                val matchedSet = matchedTargets.toSet()
                val missingSet = expectedTargets - matchedSet
                val detailsSnapshot = matchedDetails.toMap()

                evaluateVerificationResult(
                    simulated = simulated,
                    expectedTargets = expectedTargets,
                    matchedTargets = matchedSet,
                    missingTargets = missingSet,
                    matchedDetails = detailsSnapshot,
                    triggerLocation = triggerLocation
                )
            } finally {
                _state.value = _state.value.copy(
                    isScanningNow = false,
                    scanSecondsRemaining = 0
                )
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                recomputeStatusOnly()
            }
        }
    }

    private fun processVerificationPacket(
        result: ScanResult,
        table: FindMyBeaconMatcher.BeaconTargetTable,
        matchedTargets: MutableSet<NearbyTargetKind>,
        wideChecked: ConcurrentHashMap<String, Boolean>,
        rpaCache: ConcurrentHashMap<String, Boolean>,
        onMatch: (NearbyTargetKind, String) -> Unit
    ) {
        val rssi = result.rssi
        if (rssi == 127 || rssi < -115 || rssi > 20) return
        val record = result.scanRecord ?: return
        val macUpper = result.device?.address?.uppercase() ?: return
        val macBytes = FindMyBeaconMatcher.parseMacBytes(macUpper) ?: return

        val mfg = record.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)
        val dult = record.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
        val hasDultUuid = record.serviceUuids?.contains(FindMyBeaconMatcher.DULT_PARCEL) == true

        var matchedFindMy = false

        // 1) Apple Manufacturer Data 0x004C: Find My 0x12 (kurz & lang) + Continuity 0x07
        if (mfg != null && mfg.isNotEmpty()) {
            var offset = 0
            while (offset + 2 <= mfg.size) {
                val type = mfg[offset].toInt() and 0xFF
                val rawLen = mfg[offset + 1].toInt() and 0xFF
                val len = if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
                val payloadStart = offset + 2
                val payloadEnd = payloadStart + len
                if (len <= 0 || payloadEnd > mfg.size) break

                when (type) {
                    FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING -> {
                        val payload = mfg.copyOfRange(payloadStart, payloadEnd)
                        val hit = if (len == FindMyBeaconMatcher.OFFLINE_FINDING_LONG_LEN) {
                            val advKey = FindMyBeaconMatcher.reconstructAdvKey(macBytes, payload)
                            table.byAdvKey[advKey.toHexLower()]
                                ?: table.byMac[macUpper]?.minByOrNull { abs(it.delta) }
                        } else if (len >= FindMyBeaconMatcher.OFFLINE_FINDING_SHORT_MIN_LEN) {
                            table.byMac[macUpper]?.minByOrNull { abs(it.delta) }
                        } else null

                        if (hit != null) {
                            matchedFindMy = true
                            FindMyBeaconMatcher.saveLearnedStep(
                                appContext,
                                hit.kind,
                                hit.step,
                                isSecondary = !hit.ratchetLabel.startsWith("primary")
                            )
                            val isSeparated = len == FindMyBeaconMatcher.OFFLINE_FINDING_LONG_LEN
                            if (hit.kind == NearbyTargetKind.CASE) {
                                (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                                    ?.ownerKeepAliveManager
                                    ?.onCaseFindMyObserved(
                                        macUpper = macUpper,
                                        device = null,
                                        matchedStep = hit.step,
                                        isSeparated = isSeparated,
                                        findMyStatusByte = payload.firstOrNull()?.toInt()?.and(0xFF),
                                        rssi = rssi
                                    )
                            }
                            val tag = if (isSeparated) "0x12 Separated" else "0x12 Nearby"
                            onMatch(hit.kind, "$tag $macUpper ($rssi dBm)")
                        } else {
                            triggerInlineWideSearch(macUpper, rssi, isDult = false, table, matchedTargets, wideChecked, onMatch)
                        }
                    }

                    FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING -> {
                        val device = activeAppleDevice()
                        if (device != null) {
                            val magicKeys = device.state.value.magicKeys
                            if (len >= 17 && mfg[payloadStart] == 0x06.toByte()) {
                                val encKey = magicKeys[MagicKeyType.ENC_KEY]
                                if (encKey != null) {
                                    val encrypted = mfg.copyOfRange(payloadStart + 1, payloadStart + 17)
                                    val pt = FindMyBeaconMatcher.decryptBlock(encrypted, encKey)
                                    if (pt != null && FindMyBeaconMatcher.decryptsAsValidCasePacket(encrypted, encKey)) {
                                        (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                                            ?.ownerKeepAliveManager
                                            ?.onCaseAdvDecrypted(pt, macUpper)
                                        onMatch(NearbyTargetKind.CASE, "Continuity 0x07 Case ($rssi dBm)")
                                    }
                                }
                            } else if (FindMyBeaconMatcher.isVerifiedDeviceRpa(macUpper, device, rpaCache)) {
                                // Verifizierte AirPods-RPA: nur als Bud-Fallback, wenn nicht getrennte Bud-Keys fehlen
                                val outBuds = listOf(NearbyTargetKind.LEFT_BUD, NearbyTargetKind.RIGHT_BUD)
                                    .filter { FindMyBeaconMatcher.isBudOutOfCase(FindMyBeaconMatcher.componentStatusOf(device, it)) }
                                if (outBuds.size == 1) {
                                    onMatch(outBuds.first(), "Continuity 0x07 RPA ($rssi dBm)")
                                }
                            }
                        }
                    }
                }
                offset = payloadEnd
            }
        }

        // 2) Near-Owner DULT (0xFCB2) oder direkte Ratchet-MAC-Übereinstimmung
        if (!matchedFindMy) {
            val hits = table.byMac[macUpper]
            if (!hits.isNullOrEmpty()) {
                val best = hits.minBy { abs(it.delta) }
                FindMyBeaconMatcher.saveLearnedStep(
                    appContext,
                    best.kind,
                    best.step,
                    isSecondary = !best.ratchetLabel.startsWith("primary")
                )
                val tag = if (dult != null || hasDultUuid) "DULT 0xFCB2" else "FindMy 0x12"
                onMatch(best.kind, "$tag $macUpper ($rssi dBm)")
            } else if (dult != null || hasDultUuid) {
                triggerInlineWideSearch(macUpper, rssi, isDult = true, table, matchedTargets, wideChecked, onMatch)
            }
        }
    }

    private fun triggerInlineWideSearch(
        macUpper: String,
        rssi: Int,
        isDult: Boolean,
        table: FindMyBeaconMatcher.BeaconTargetTable,
        matchedTargets: Set<NearbyTargetKind>,
        wideChecked: ConcurrentHashMap<String, Boolean>,
        onMatch: (NearbyTargetKind, String) -> Unit
    ) {
        if (wideChecked.putIfAbsent(macUpper, true) != null) return
        scope.launch(Dispatchers.Default) {
            val res = FindMyBeaconMatcher.wideSearchMac(
                context = appContext,
                records = table.records,
                macUpper = macUpper,
                nowEpochMs = System.currentTimeMillis(),
                alreadyMatchedKinds = matchedTargets
            ) ?: return@launch
            val hit = res.first
            val tag = if (isDult) "DULT 0xFCB2 wide" else "0x12 wide"
            onMatch(hit.kind, "$tag $macUpper ($rssi dBm)")
        }
    }

    private suspend fun evaluateVerificationResult(
        simulated: Boolean,
        expectedTargets: Set<NearbyTargetKind>,
        matchedTargets: Set<NearbyTargetKind>,
        missingTargets: Set<NearbyTargetKind>,
        matchedDetails: Map<NearbyTargetKind, String>,
        triggerLocation: Location?
    ) {
        val now = System.currentTimeMillis()
        val anchor = _state.value.lastSeenAnchor

        // Für alle im 15s-Scan gefundenen Teile sofort die aktuelle lokale Position als Sichtung speichern
        val currentScanLoc = triggerLocation?.toLastSeenLocation()
            ?: fetchBestLocation(allowActiveFix = false)
            ?: anchor?.location
        if (currentScanLoc != null && matchedTargets.isNotEmpty()) {
            val coveredKinds = buildSet {
                addAll(matchedTargets)
                val buds = anchor?.budState ?: BudPresenceState()
                if (NearbyTargetKind.CASE in matchedTargets) {
                    if (!buds.leftOutOfCase) add(NearbyTargetKind.LEFT_BUD)
                    if (!buds.rightOutOfCase) add(NearbyTargetKind.RIGHT_BUD)
                }
            }
            recordTargetSightings(
                kinds = coveredKinds,
                location = currentScanLoc,
                timestampMs = now,
                source = if (simulated) "BLE-Scan (Lokal)" else "15s-Scan (Lokal)"
            )
        }

        // Fall A: Alle erwarteten Teile sind bei mir!
        if (missingTargets.isEmpty()) {
            val newLoc = currentScanLoc
            val updatedAnchor = LastSeenAnchor(
                timestampMs = now,
                location = newLoc,
                wifiSsid = readCurrentWifiSsid() ?: anchor?.wifiSsid,
                budState = anchor?.budState ?: BudPresenceState(),
                deviceName = anchor?.deviceName,
                source = if (simulated) "Test-Scan bestätigt (bei dir)" else "15s-Scan bestätigt (bei dir)"
            )
            persistAnchor(updatedAnchor)
            store.setNotifiedForCurrentSeparation(false)
            _state.value = _state.value.copy(
                notifiedForCurrentSeparation = false,
                lastDistanceMeters = 0f
            )

            val summary = "Alle erwarteten Teile gefunden (${formatKinds(matchedTargets)}) — Anker wandert mit."
            val outcome = LeftBehindScanOutcome(
                timestampMs = now,
                simulated = simulated,
                expectedTargets = expectedTargets,
                matchedTargets = matchedTargets,
                missingTargets = emptySet(),
                matchedDetails = matchedDetails,
                suppressedBySafeZone = null,
                alerted = false,
                summary = summary
            )
            store.saveLastOutcome(outcome)
            _state.value = _state.value.copy(
                lastScanOutcome = outcome,
                triggerDetail = "Bei dir erkannt — neuer Exit-Trigger gesetzt"
            )
            if (!isConnectedNow && _state.value.enabled) {
                rearmExitTrigger()
            }
            Log.i(TAG, summary)
            return
        }

        // Fall B: Mindestens ein erwartetes Teil fehlt (Case oder einzelner Bud)!
        val matchingZone = findMatchingSafeZone(
            anchor?.location,
            anchor?.wifiSsid,
            _state.value.safeZones
        )
        if (matchingZone != null) {
            val summary = "Fehlend: ${formatKinds(missingTargets)} — unterdrückt durch Safe Zone „${matchingZone.name}“."
            val outcome = LeftBehindScanOutcome(
                timestampMs = now,
                simulated = simulated,
                expectedTargets = expectedTargets,
                matchedTargets = matchedTargets,
                missingTargets = missingTargets,
                matchedDetails = matchedDetails,
                suppressedBySafeZone = matchingZone.name,
                alerted = false,
                summary = summary
            )
            store.saveLastOutcome(outcome)
            _state.value = _state.value.copy(
                lastScanOutcome = outcome,
                matchingSafeZoneName = matchingZone.name,
                triggerDetail = "Safe Zone „${matchingZone.name}“ aktiv"
            )
            Log.i(TAG, summary)
            return
        }

        // Keine Safe Zone greift -> Benachrichtigung auslösen (Anti-Spam beachten!)
        val shouldNotify = simulated || !store.isNotifiedForCurrentSeparation()
        if (shouldNotify) {
            if (!simulated) {
                store.setNotifiedForCurrentSeparation(true)
                _state.value = _state.value.copy(notifiedForCurrentSeparation = true)
            }
            val addressLine = anchor?.location?.let { resolveAddressLine(it) }
            postLeftBehindNotification(
                missingTargets = missingTargets,
                anchor = anchor,
                addressLine = addressLine
            )
        }

        val summary = buildString {
            append("Zurückgelassen: ${formatKinds(missingTargets)}")
            if (matchedTargets.isNotEmpty()) {
                append(" (gefunden: ${formatKinds(matchedTargets)})")
            }
            if (shouldNotify) append(" — Warnung ausgelöst!")
        }
        val outcome = LeftBehindScanOutcome(
            timestampMs = now,
            simulated = simulated,
            expectedTargets = expectedTargets,
            matchedTargets = matchedTargets,
            missingTargets = missingTargets,
            matchedDetails = matchedDetails,
            suppressedBySafeZone = null,
            alerted = shouldNotify,
            summary = summary
        )
        store.saveLastOutcome(outcome)
        _state.value = _state.value.copy(
            lastScanOutcome = outcome,
            triggerDetail = "Warnung für ${formatKinds(missingTargets)} ausgelöst"
        )
        Log.w(TAG, summary)
    }

    // ── High-Priority Notification & Direkt-Aktionen ──────────────────────────────

    @SuppressLint("MissingPermission")
    private fun postLeftBehindNotification(
        missingTargets: Set<NearbyTargetKind>,
        anchor: LastSeenAnchor?,
        addressLine: String?
    ) {
        ensureNotificationChannel()
        if (!hasNotificationPermission()) {
            Log.w(TAG, "POST_NOTIFICATIONS fehlt — kann Warnung nicht anzeigen")
            return
        }
        val nm = notificationManager ?: return

        val whatText = formatKinds(missingTargets)
        val deviceTitle = anchor?.deviceName?.takeIf { it.isNotBlank() } ?: "AirPods"
        val title = "$whatText zurückgelassen"

        val sinceStr = anchor?.timestampMs?.takeIf { it > 0L }?.let {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it))
        }
        val placeStr = addressLine ?: anchor?.location?.let {
            "%.5f, %.5f".format(Locale.US, it.latitude, it.longitude)
        } ?: "Unbekannter Ort"

        val body = buildString {
            append("$deviceTitle: $whatText")
            if (sinceStr != null) append(" seit $sinceStr")
            append(" in der Nähe von $placeStr.")
        }

        // Aktion 1: „Auf Karte zeigen“ -> öffnet normale LibrePods Find-My-Karte direkt auf lastSeenLocation
        val mapIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_FIND_MY, true)
            putExtra(EXTRA_TRIGGER_FETCH, true)
            putExtra(EXTRA_FOCUS_LABEL, "$whatText (zuletzt gesehen)")
            anchor?.location?.let {
                putExtra(EXTRA_FOCUS_LAT, it.latitude)
                putExtra(EXTRA_FOCUS_LNG, it.longitude)
            }
        }
        val mapPendingIntent = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID + 1,
            mapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Aktion 2: „Diesen Ort ignorieren“ -> speichert lastSeenLocation direkt als neue Safe Zone
        val ignoreIntent = Intent(appContext, LeftBehindActionReceiver::class.java).apply {
            action = LeftBehindActionReceiver.ACTION_IGNORE_LOCATION
        }
        val ignorePendingIntent = PendingIntent.getBroadcast(
            appContext,
            NOTIFICATION_ID + 2,
            ignoreIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_airpods)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(mapPendingIntent)
            .addAction(0, "Auf Karte zeigen", mapPendingIntent)
            .addAction(0, "Diesen Ort ignorieren", ignorePendingIntent)
            .build()

        runCatching { nm.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.e(TAG, "Notification konnte nicht angezeigt werden", it) }
    }

    fun cancelAlertNotification() {
        runCatching { notificationManager?.cancel(NOTIFICATION_ID) }
    }

    // ── Standort, WLAN & Hilfsmethoden ────────────────────────────────────────────

    private suspend fun captureAnchorNow(
        source: String,
        budStateOverride: BudPresenceState? = null,
        deviceNameOverride: String? = null,
        sightingKindsOverride: Set<NearbyTargetKind>? = null,
        force: Boolean
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && (nowElapsed - lastAnchorRefreshElapsedMs) < ANCHOR_REFRESH_MIN_INTERVAL_MS) {
            return
        }
        lastAnchorRefreshElapsedMs = nowElapsed

        val now = System.currentTimeMillis()
        val prev = _state.value.lastSeenAnchor
        val location = fetchBestLocation(allowActiveFix = force) ?: prev?.location
        val wifi = readCurrentWifiSsid()
        val device = activeAppleDevice()
        val budState = budStateOverride ?: device?.let(::readBudState) ?: prev?.budState ?: BudPresenceState()
        val deviceName = deviceNameOverride ?: device?.let(::deviceNameOf) ?: prev?.deviceName

        val anchor = LastSeenAnchor(
            timestampMs = now,
            location = location,
            wifiSsid = wifi,
            budState = budState,
            deviceName = deviceName,
            source = source
        )
        persistAnchor(anchor)

        if (location != null) {
            val kinds = sightingKindsOverride ?: NearbyTargetKind.entries.toSet()
            recordTargetSightings(
                kinds = kinds,
                location = location,
                timestampMs = now,
                source = source
            )
        }
    }

    private fun recordTargetSightings(
        kinds: Set<NearbyTargetKind>,
        location: LastSeenLocation,
        timestampMs: Long,
        source: String
    ) {
        if (kinds.isEmpty()) return
        val next = _state.value.targetSightings.toMutableMap()
        for (kind in kinds) {
            next[kind] = LocalTargetSighting(
                kind = kind,
                timestampMs = timestampMs,
                location = location,
                source = source
            )
        }
        store.saveTargetSightings(next)
        _state.value = _state.value.copy(targetSightings = next)
    }

    private fun persistAnchor(anchor: LastSeenAnchor) {
        store.saveAnchor(anchor)
        val matchingZone = findMatchingSafeZone(anchor.location, anchor.wifiSsid, _state.value.safeZones)
        _state.value = _state.value.copy(
            lastSeenAnchor = anchor,
            matchingSafeZoneName = matchingZone?.name
        )
        recomputeStatusOnly()
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchBestLocation(allowActiveFix: Boolean): LastSeenLocation? {
        if (!hasLocationPermission()) return null
        val lm = locationManager ?: return null

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                lm.allProviders.contains(LocationManager.FUSED_PROVIDER)
            ) add(LocationManager.FUSED_PROVIDER)
            if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
            if (lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) add(LocationManager.PASSIVE_PROVIDER)
        }

        val candidates = providers.mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        }
        val now = System.currentTimeMillis()
        val bestLast = candidates
            .sortedWith(
                compareByDescending<Location> { (now - it.time) < FRESH_LOCATION_MAX_AGE_MS }
                    .thenBy { it.accuracy }
                    .thenByDescending { it.time }
            )
            .firstOrNull()

        val lastIsFresh = bestLast != null && (now - bestLast.time) < FRESH_LOCATION_MAX_AGE_MS && bestLast.accuracy <= 65f
        if (lastIsFresh || !allowActiveFix) {
            return bestLast?.toLastSeenLocation()
        }

        // Einmaligen frischen Fix anfordern (Timeout 4 s)
        val activeProvider = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> null
        } ?: return bestLast?.toLastSeenLocation()

        val fresh = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<Location?> { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                runCatching {
                    lm.getCurrentLocation(activeProvider, signal, locationExecutor) { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
        return (fresh ?: bestLast)?.toLastSeenLocation()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun readCurrentWifiSsid(): String? {
        if (!hasFineLocationPermission()) return null
        // 1) Moderne API via ConnectivityManager + NetworkCapabilities
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val info = caps.transportInfo as? WifiInfo
                val cleaned = cleanWifiSsid(info?.ssid)
                if (cleaned != null) return cleaned
            }
        }
        // 2) Fallback über WifiManager
        return runCatching {
            val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            cleanWifiSsid(wm?.connectionInfo?.ssid)
        }.getOrNull()
    }

    private fun cleanWifiSsid(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim().removePrefix("\"").removeSuffix("\"")
        if (trimmed.isBlank() || trimmed.equals("<unknown ssid>", ignoreCase = true)) return null
        return trimmed
    }

    private suspend fun resolveAddressLine(location: LastSeenLocation): String? =
        withContext(Dispatchers.IO) {
            if (!Geocoder.isPresent()) return@withContext null
            val geocoder = Geocoder(appContext, Locale.getDefault())
            withTimeoutOrNull(2_500L) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    suspendCancellableCoroutine<String?> { cont ->
                        runCatching {
                            geocoder.getFromLocation(
                                location.latitude,
                                location.longitude,
                                1,
                                object : Geocoder.GeocodeListener {
                                    override fun onGeocode(addresses: MutableList<Address>) {
                                        if (cont.isActive) cont.resume(formatAddress(addresses.firstOrNull()))
                                    }

                                    override fun onError(errorMessage: String?) {
                                        if (cont.isActive) cont.resume(null)
                                    }
                                }
                            )
                        }.onFailure { if (cont.isActive) cont.resume(null) }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    runCatching {
                        formatAddress(geocoder.getFromLocation(location.latitude, location.longitude, 1)?.firstOrNull())
                    }.getOrNull()
                }
            }
        }

    private fun formatAddress(addr: Address?): String? {
        if (addr == null) return null
        val street = listOfNotNull(addr.thoroughfare, addr.subThoroughfare).joinToString(" ").trim()
        val city = addr.locality ?: addr.subAdminArea
        return listOfNotNull(
            street.takeIf { it.isNotBlank() },
            city?.takeIf { it.isNotBlank() }
        ).joinToString(", ").takeIf { it.isNotBlank() }
            ?: addr.getAddressLine(0)?.takeIf { it.isNotBlank() }
    }

    private fun findMatchingSafeZone(
        location: LastSeenLocation?,
        wifiSsid: String?,
        zones: List<SafeZone>
    ): SafeZone? = zones.firstOrNull { it.matches(location, wifiSsid) }

    private fun recomputeStatusOnly() {
        val st = _state.value
        val matchingZone = findMatchingSafeZone(
            st.lastSeenAnchor?.location,
            st.lastSeenAnchor?.wifiSsid,
            st.safeZones
        )
        val status = computeTriggerStatus(
            enabled = st.enabled,
            hasKeys = st.hasBeaconKeys,
            isConnected = isConnectedNow,
            isScanning = st.isScanningNow,
            armed = exitTriggerArmed,
            notified = st.notifiedForCurrentSeparation,
            matchingSafeZone = matchingZone,
            anchor = st.lastSeenAnchor
        )
        _state.value = st.copy(
            triggerStatus = status,
            matchingSafeZoneName = matchingZone?.name
        )
    }

    private fun computeTriggerStatus(
        enabled: Boolean,
        hasKeys: Boolean,
        isConnected: Boolean,
        isScanning: Boolean,
        armed: Boolean,
        notified: Boolean,
        matchingSafeZone: SafeZone?,
        anchor: LastSeenAnchor?
    ): LeftBehindTriggerStatus = when {
        isScanning -> LeftBehindTriggerStatus.VERIFYING_15S
        !enabled -> LeftBehindTriggerStatus.DISABLED
        !hasKeys -> LeftBehindTriggerStatus.MISSING_KEYS
        isConnected -> LeftBehindTriggerStatus.CONNECTED
        notified -> LeftBehindTriggerStatus.ALERTED
        matchingSafeZone != null && !armed -> LeftBehindTriggerStatus.SUPPRESSED_SAFE_ZONE
        armed -> LeftBehindTriggerStatus.ARMED_EXIT_TRIGGER
        anchor?.location == null -> LeftBehindTriggerStatus.WAITING_FOR_ANCHOR
        else -> LeftBehindTriggerStatus.WAITING_FOR_ANCHOR
    }

    private fun formatKinds(kinds: Set<NearbyTargetKind>): String {
        if (kinds.containsAll(setOf(NearbyTargetKind.CASE, NearbyTargetKind.LEFT_BUD, NearbyTargetKind.RIGHT_BUD))) {
            return "AirPods (Case & Buds)"
        }
        return kinds.sortedBy { it.ordinal }.joinToString(" & ") {
            when (it) {
                NearbyTargetKind.CASE -> "Ladecase"
                NearbyTargetKind.LEFT_BUD -> "Linker AirPod"
                NearbyTargetKind.RIGHT_BUD -> "Rechter AirPod"
            }
        }.ifBlank { "AirPods" }
    }

    private fun readBudState(device: AppleDevice): BudPresenceState {
        val left = FindMyBeaconMatcher.isBudOutOfCase(
            FindMyBeaconMatcher.componentStatusOf(device, NearbyTargetKind.LEFT_BUD)
        )
        val right = FindMyBeaconMatcher.isBudOutOfCase(
            FindMyBeaconMatcher.componentStatusOf(device, NearbyTargetKind.RIGHT_BUD)
        )
        return BudPresenceState(
            leftOutOfCase = left,
            rightOutOfCase = right,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun deviceNameOf(device: AppleDevice): String? =
        device.metadata.value.name.takeIf { it.isNotBlank() }
            ?: runCatching { device.bluetoothDevice.alias }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun activeAppleDevice(): AppleDevice? {
        val list = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?: return null
        return list.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: list.firstOrNull()
    }

    private fun Location.toLastSeenLocation(): LastSeenLocation = LastSeenLocation(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracy,
        provider = provider.orEmpty()
    )

    // ── Berechtigungs-Checks ──────────────────────────────────────────────────────

    fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            hasFineLocationPermission()
        }

    fun hasNotificationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    fun hasLocationPermission(): Boolean =
        hasFineLocationPermission() ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    fun hasBackgroundLocationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            hasLocationPermission()
        }
}
