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

package me.kavishdevar.librepods.services

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow

@SuppressLint("AccessibilityPolicy")
class LibrePodsAccessibilityService: AccessibilityService() {
    companion object {
        val instance = MutableStateFlow(null as LibrePodsAccessibilityService?)

        val isCameraOpen = MutableStateFlow(false)

        /**
         * When `true`, the service automatically confirms the system pairing dialog.
         *
         * Only set while the proximity card has initiated pairing — otherwise unrelated
         * pairing requests would also be confirmed without asking.
         */
        @Volatile
        var autoConfirmPairing = false
        private var pairingName: String? = null
        private var pairingDeadline = 0L

        fun beginPairing(name: String?) {
            pairingName = name?.trim()?.takeIf { it.length >= 3 }
            pairingDeadline = android.os.SystemClock.elapsedRealtime() + 20_000L
            autoConfirmPairing = true
        }

        private var redirect: Triple<String, String, Long>? = null
        private var returningMac: String? = null

        fun consumeRedirect(intent: Intent): String? {
            val expected = redirect ?: return null
            if (intent.getStringExtra("redirect_token") != expected.first ||
                intent.getStringExtra("address") != expected.second ||
                android.os.SystemClock.elapsedRealtime() > expected.third) return null
            redirect = null
            return expected.second
        }

        val cameraPackages = mutableSetOf(
            "com.google.android.GoogleCamera",
            "com.sec.android.app.camera",
            "com.android.camera",
            "com.android.camera2",
            "com.oppo.camera",
            "com.oplus.camera",
            "com.oneplus.camera",
            "com.xiaomi.camera",
            "com.huawei.camera",
            "com.sonyericsson.android.camera",
            "com.nothing.camera",
            "com.motorola.camera2",
            "com.motorola.camera3",
            "net.sourceforge.opencamera",
            "org.codeaurora.snapcam"
        )

        private val BLUETOOTH_SETTINGS_PACKAGES = setOf(
            "com.oplus.wirelesssettings",
            "com.android.settings",
            "com.google.android.settings"
        )

        private val DETAIL_SCREEN_KEYWORDS = listOf(
            "unpair", "entkoppeln",
            "forget", "vergessen",
            "rename", "umbenennen",
            "media audio", "medien-audio", "medienaudio",
            "phone calls", "telefonanrufe",
            "disconnect", "trennen",
            "device details", "gerätedetails", "geraetedetails",
            "bluetooth address", "mac-adresse", "mac address",
            "use for", "verwenden für", "verwenden fuer",
            "hd audio", "le audio",
            "contact sharing", "kontaktfreigabe",
            "spatial audio", "räumliches audio",
            "in-ear", "im ohr"
        )

        private val LIST_SCREEN_EXCLUDE_KEYWORDS = listOf(
            "paired devices", "gekoppelte geräte", "gekoppelte geraete",
            "available devices", "verfügbare geräte", "verfuegbare geraete",
            "other devices", "andere geräte", "andere geraete",
            "previously connected", "zuvor verbunden",
            "pair new device", "neues gerät koppeln", "neues geraet koppeln",
            "visible to other devices", "für andere geräte sichtbar"
        )

        private val DIALOG_CLASS_KEYWORDS = listOf(
            "dialog", "popup", "toast", "menu", "bottomsheet", "inputmethod", "permission"
        )

        private val VOLUME_SILENT_KEYWORDS = listOf(
            "silent mode", "stummmodus", "lautlos", "stumm", "mute"
        )

        private val REGULAR_QS_GRID_KEYWORDS = listOf(
            "wi-fi", "wlan", "flashlight", "taschenlampe",
            "airplane", "flugmodus", "hotspot",
            "mobile data", "mobile daten", "auto-rotate", "automatisch drehen"
        )

        private val NATIVE_NOISE_TILE_KEYWORDS = listOf(
            "noise control", "geräuschkontrolle", "geräuschkontr."
        )

        @Volatile
        private var suppressDetailUntilMs: Long = 0L

        @Volatile
        private var reenterCooldownUntilMs: Long = 0L

        /**
         * Called when [ColorOsAirPodsSettingsActivity] finishes after being launched via the
         * Non-Root Accessibility `(i)` redirect, so returning to the underlying Bluetooth detail
         * page smoothly pops straight back to the Bluetooth device list without looping.
         */
        fun notifyColorOsScreenClosed(mac: String) {
            returningMac = mac
            val now = android.os.SystemClock.elapsedRealtime()
            suppressDetailUntilMs = now + 2_500L
            reenterCooldownUntilMs = now + 1_500L
        }
    }

    private val pairingHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var detailRedirectRunnable: Runnable? = null
    private var lastRedirectedAtMs: Long = 0L
    private var pendingClickedAirPodsMac: String? = null
    private var pendingClickedAtMs: Long = 0L
    private var volumeControlsOverlay: me.kavishdevar.librepods.presentation.overlays.ColorOsVolumeControlsOverlay? = null
    private var lastVolumeEvalMs: Long = 0L
    private var volumeWatchdogRunnable: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance.value = this
        volumeControlsOverlay?.hide()
        volumeControlsOverlay = me.kavishdevar.librepods.presentation.overlays.ColorOsVolumeControlsOverlay(this)
    }

    override fun onDestroy() {
        hideVolumeOverlay()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            when (event?.eventType) {
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                    // Ultra-fast O(1) filter: ignore all non-SystemUI content updates completely.
                    val pkg = event.packageName?.toString() ?: return
                    if (pkg != "com.android.systemui") return
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastVolumeEvalMs < 160L) return
                    lastVolumeEvalMs = now
                    evaluateVolumeSliderOverlay()
                }
                AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                    val packageName = event.packageName?.toString() ?: return
                    if (packageName in BLUETOOTH_SETTINGS_PACKAGES) {
                        handleBluetoothRowClick(event)
                    }
                }
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    val packageName = event.packageName?.toString() ?: return
                    val className = event.className?.toString().orEmpty()
                    val isCamera = isCameraPackage(packageName)
                    val isTransientOverlay = isTransientCameraOverlay(packageName, className)
                    if (isCamera) {
                        isCameraOpen.value = true
                    } else if (!isTransientOverlay) {
                        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                        isCameraOpen.value = rootPkg != null && isCameraPackage(rootPkg)
                    }

                    if (autoConfirmPairing && packageName in BLUETOOTH_SETTINGS_PACKAGES &&
                        isPairingDialog(event)) {
                        confirmPairing(event.windowId, packageName)
                    }

                    if (packageName == "com.android.systemui") {
                        lastVolumeEvalMs = android.os.SystemClock.elapsedRealtime()
                        evaluateVolumeSliderOverlay()
                    } else if (packageName != this.packageName) {
                        hideVolumeOverlay()
                    }

                    handleBluetoothDetailRedirect(packageName, className)
                }
            }
        } catch (e: Exception) {
            Log.e("OptionalAccessibility", "Error handling accessibility event", e)
        }
    }

    private fun hideVolumeOverlay() {
        volumeWatchdogRunnable?.let { pairingHandler.removeCallbacks(it) }
        volumeWatchdogRunnable = null
        volumeControlsOverlay?.hide()
    }

    private fun scheduleVolumeWatchdog() {
        volumeWatchdogRunnable?.let { pairingHandler.removeCallbacks(it) }
        val r = Runnable {
            if (volumeControlsOverlay?.isVisible == true) {
                evaluateVolumeSliderOverlay()
            }
        }
        volumeWatchdogRunnable = r
        pairingHandler.postDelayed(r, 350L)
    }

    private fun evaluateVolumeSliderOverlay() {
        if (!me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this) ||
            me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isNativeHooksEnabled(this)
        ) {
            hideVolumeOverlay()
            return
        }

        val pm = getSystemService(android.os.PowerManager::class.java)
        if (pm?.isInteractive == false ||
            me.kavishdevar.librepods.xposed.coloros.isDisplayLandscape(this)
        ) {
            hideVolumeOverlay()
            return
        }

        val output = runCatching {
            val audio = getSystemService(android.media.AudioManager::class.java)
            val media = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build()
            if (audio.mode == android.media.AudioManager.MODE_NORMAL)
                audio.getAudioDevicesForAttributes(media).singleOrNull() else audio.communicationDevice
        }.getOrNull()
        val connectedAirPods = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<me.kavishdevar.librepods.core.devices.AppleDevice>()
            ?.singleOrNull { device ->
                output != null && output.type in setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                    device.connectionState.value == me.kavishdevar.librepods.core.devices.ConnectionState.CONNECTED &&
                    (output.address.equals(device.macAddress.value, true) ||
                        (output.address in listOf("", "00:00:00:00:00:00", "02:00:00:00:00:00") &&
                            output.productName.isNotBlank() &&
                            output.productName.toString().equals(device.metadata.value.name, true)))
            }
        if (connectedAirPods == null) {
            hideVolumeOverlay()
            return
        }

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val density = dm.density

        val airPodsNames = buildList {
            connectedAirPods.metadata.value.name.trim().takeIf { it.length >= 3 }?.let { add(it.lowercase(java.util.Locale.ROOT)) }
            runCatching { connectedAirPods.bluetoothDevice.name }.getOrNull()?.trim()?.takeIf { it.length >= 3 }
                ?.let { add(it.lowercase(java.util.Locale.ROOT)) }
        }

        val roots = buildList {
            runCatching { windows }.getOrNull()?.forEach { w ->
                val r = w.root
                if (r != null && r.packageName?.toString() == "com.android.systemui") add(r)
            }
            rootInActiveWindow?.takeIf { it.packageName?.toString() == "com.android.systemui" }?.let { active ->
                if (none { it == active }) add(active)
            }
        }

        if (roots.isEmpty()) {
            hideVolumeOverlay()
            return
        }

        var matchedSilentRect: android.graphics.Rect? = null
        var matchedWindow = false
        val diagSamples = mutableListOf<String>()

        for (root in roots) {
            var hasNativeNoiseControl = false
            var hasCenteredAirPodsHeader = false
            var hasTallCenteredSlider = false
            var silentRect: android.graphics.Rect? = null
            val visibleQsTiles = mutableSetOf<String>()

            fun scan(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 18 || hasNativeNoiseControl) return
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                val visible = rect.width() > 0 && rect.height() > 0 && node.isVisibleToUser

                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                val tLow = t.lowercase(java.util.Locale.ROOT)
                val dLow = d.lowercase(java.util.Locale.ROOT)
                val label = if (tLow.isNotEmpty()) tLow else dLow

                if (visible) {
                    if (label.isNotEmpty() && label.length <= 36) {
                        if (NATIVE_NOISE_TILE_KEYWORDS.any { label.contains(it) }) {
                            hasNativeNoiseControl = true
                            return
                        }
                        // Track regular Control Center grid tiles that are actually visible to the user
                        // (e.g. Wi-Fi, Flashlight, OShare, Hotspot) so normal Control Center never triggers.
                        for (kw in REGULAR_QS_GRID_KEYWORDS) {
                            if (label == kw || (label.length <= 20 && label.contains(kw))) {
                                visibleQsTiles.add(kw)
                                break
                            }
                        }
                        if (!hasCenteredAirPodsHeader &&
                            rect.top in (screenH * 0.08f).toInt()..(screenH * 0.30f).toInt() &&
                            rect.centerX() in (screenW * 0.34f).toInt()..(screenW * 0.66f).toInt() &&
                            airPodsNames.any { label.contains(it) }
                        ) {
                            hasCenteredAirPodsHeader = true
                            diagSamples.add("hdr='$label'@${rect.toShortString()}")
                        }
                        // In ColorOS 17 Expanded Volume Slider, the "Silent mode" label sits near ~82-86% Y
                        // (circle top ~76% Y). Require the label itself to be below 75% Y.
                        if (silentRect == null &&
                            rect.top > (screenH * 0.75f).toInt() &&
                            rect.width() < (screenW * 0.48f).toInt() &&
                            VOLUME_SILENT_KEYWORDS.any { label == it || label.contains(it) }
                        ) {
                            var tileRect = android.graphics.Rect(rect)
                            var cur: android.view.accessibility.AccessibilityNodeInfo? = node
                            val minTileH = (76f * density).toInt()
                            val maxTileH = (180f * density).toInt()
                            val maxTileW = (180f * density).toInt()
                            for (step in 0..3) {
                                val p = cur?.parent ?: break
                                val pr = android.graphics.Rect()
                                p.getBoundsInScreen(pr)
                                if (pr.height() in minTileH..maxTileH && pr.width() in minTileH..maxTileW) {
                                    tileRect = pr
                                    break
                                }
                                if (pr.width() > screenW * 0.6f) break
                                cur = p
                            }
                            if (tileRect.height() < minTileH) {
                                tileRect.top = (tileRect.top - (70f * density).toInt()).coerceAtLeast((screenH * 0.72f).toInt())
                            }
                            silentRect = tileRect
                            diagSamples.add("silent='$label'@${tileRect.toShortString()}")
                        }
                    }

                    // Expanded Volume Slider has a tall centered glass pill (~26% W, ~40% H, ~50% X).
                    if (!hasTallCenteredSlider &&
                        rect.height() > rect.width() * 1.45f &&
                        rect.height() > (screenH * 0.28f).toInt() &&
                        rect.width() in (screenW * 0.12f).toInt()..(screenW * 0.44f).toInt() &&
                        rect.centerX() in (screenW * 0.40f).toInt()..(screenW * 0.60f).toInt() &&
                        rect.top in (screenH * 0.18f).toInt()..(screenH * 0.42f).toInt()
                    ) {
                        hasTallCenteredSlider = true
                        diagSamples.add("slider=${node.className?.toString()?.substringAfterLast('.')}@${rect.toShortString()}")
                    }
                }

                for (i in 0 until node.childCount) {
                    scan(node.getChild(i), depth + 1)
                    if (hasNativeNoiseControl) return
                }
            }

            scan(root, 0)
            val isExpandedVolume = !hasNativeNoiseControl &&
                visibleQsTiles.size < 2 &&
                silentRect != null &&
                hasCenteredAirPodsHeader
            if (isExpandedVolume) {
                Log.i(
                    "ColorOsVolumeOverlay",
                    "Matched Expanded Volume Slider: qsTiles=$visibleQsTiles hdr=$hasCenteredAirPodsHeader slider=$hasTallCenteredSlider samples=$diagSamples"
                )
                matchedSilentRect = silentRect
                matchedWindow = true
                break
            } else if (hasCenteredAirPodsHeader || silentRect != null || hasTallCenteredSlider) {
                Log.i(
                    "ColorOsVolumeOverlay",
                    "Skipped SysUI window: qsTiles=$visibleQsTiles hdr=$hasCenteredAirPodsHeader slider=$hasTallCenteredSlider silent=${silentRect != null} nativeNoise=$hasNativeNoiseControl samples=$diagSamples"
                )
            }
        }

        if (matchedWindow) {
            volumeControlsOverlay?.show(connectedAirPods, matchedSilentRect, screenW, screenH)
            scheduleVolumeWatchdog()
        } else {
            hideVolumeOverlay()
        }
    }

    private data class KnownAirPodsCandidate(
        val mac: String,
        val names: List<String>
    )

    private fun knownAirPodsCandidates(): List<KnownAirPodsCandidate> {
        val byMac = LinkedHashMap<String, MutableSet<String>>()

        fun addCandidate(mac: String?, vararg names: String?) {
            val normalizedMac = mac?.trim()?.uppercase(java.util.Locale.ROOT)
                ?.takeIf { it.isNotBlank() } ?: return
            val set = byMac.getOrPut(normalizedMac) { linkedSetOf() }
            set.add(normalizedMac)
            for (name in names) {
                name?.trim()?.takeIf { it.length >= 3 }?.let { set.add(it) }
            }
        }

        // 1. Live / known AppleDevices in LibrePodsService
        LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<me.kavishdevar.librepods.core.devices.AppleDevice>()
            ?.forEach { dev ->
                addCandidate(
                    dev.macAddress.value,
                    dev.metadata.value.name,
                    runCatching { dev.bluetoothDevice.name }.getOrNull()
                )
            }

        // 2. Persisted local known AirPods MACs + bonded Bluetooth names (works when disconnected / without Root)
        val localKnownMacs = me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs
            .getLocalKnownAirPods(this)
        val bonded = runCatching {
            getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.bondedDevices
        }.getOrNull().orEmpty()
        for (bt in bonded) {
            val addr = runCatching { bt.address }.getOrNull()?.uppercase(java.util.Locale.ROOT) ?: continue
            val btName = runCatching { bt.name }.getOrNull()
            if (addr in localKnownMacs || addr in byMac ||
                btName?.contains("airpods", ignoreCase = true) == true
            ) {
                addCandidate(addr, btName)
            }
        }
        for (mac in localKnownMacs) {
            addCandidate(mac)
        }

        return byMac.map { (mac, names) -> KnownAirPodsCandidate(mac, names.toList()) }
    }

    private fun matchKnownAirPods(texts: List<String>): String? {
        if (texts.isEmpty()) return null
        val candidates = knownAirPodsCandidates()
        if (candidates.isEmpty()) return null
        val lowerTexts = texts.map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }
        return candidates.firstOrNull { candidate ->
            candidate.names.any { name ->
                val needle = name.trim().lowercase(java.util.Locale.ROOT)
                needle.length >= 3 && lowerTexts.any { it.contains(needle) }
            }
        }?.mac
    }

    /**
     * Tracks taps on the `(i)` / "Device settings" button next to a known AirPods row in
     * Bluetooth Settings so that the immediately following Device Detail window can be
     * redirected instantaneously without waiting for full detail-view inflation.
     */
    private fun handleBluetoothRowClick(event: AccessibilityEvent) {
        if (!me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this)) return
        val source = event.source ?: return
        val viewId = source.viewIdResourceName.orEmpty().lowercase(java.util.Locale.ROOT)
        val desc = source.contentDescription?.toString().orEmpty().lowercase(java.util.Locale.ROOT)
        val looksLikeDetailButton =
            viewId.contains("devicedetails") ||
                viewId.contains("device_details") ||
                viewId.contains("settings_button") ||
                desc.contains("device settings") ||
                desc.contains("geräteeinstellungen") ||
                desc.contains("geraeteeinstellungen") ||
                desc.contains("details")
        if (!looksLikeDetailButton) return

        // Walk up to the RecyclerView row container to read the device title next to the `(i)` icon.
        var row: android.view.accessibility.AccessibilityNodeInfo? = source
        var matchedMac: String? = null
        for (step in 0..4) {
            val parent = row?.parent ?: break
            val rowTexts = mutableListOf<String>()
            collectNodeTexts(parent, rowTexts, depth = 0)
            // Stop climbing if we accidentally reached the whole RecyclerView list
            val joined = rowTexts.joinToString("\n").lowercase(java.util.Locale.ROOT)
            if (LIST_SCREEN_EXCLUDE_KEYWORDS.any { joined.contains(it) }) break
            matchedMac = matchKnownAirPods(rowTexts)
            if (matchedMac != null) break
            row = parent
        }

        if (matchedMac != null) {
            pendingClickedAirPodsMac = matchedMac
            pendingClickedAtMs = android.os.SystemClock.elapsedRealtime()
            Log.i("AccessibilityService", "Tracked Bluetooth (i) tap for AirPods $matchedMac")
            // Also schedule a short fallback check in case the OEM replaces a Fragment in-place
            // without emitting TYPE_WINDOW_STATE_CHANGED.
            detailRedirectRunnable?.let { pairingHandler.removeCallbacks(it) }
            val r = Runnable { checkBluetoothDetailAttempt(attempt = 0, className = "after_click") }
            detailRedirectRunnable = r
            pairingHandler.postDelayed(r, 140L)
        }
    }

    /**
     * Non-Root ColorOS 17 Bluetooth `(i)` redirect:
     * When the stock Bluetooth Device Detail window opens for a known AirPods device (meaning
     * native Xposed hooks did not intercept it — e.g. Non-Root or `vendor_id_hook` OFF),
     * immediately opens our rebuilt [ColorOsAirPodsSettingsActivity] on top.
     */
    private fun handleBluetoothDetailRedirect(packageName: String, className: String) {
        if (packageName !in BLUETOOTH_SETTINGS_PACKAGES) return
        val clsLower = className.lowercase(java.util.Locale.ROOT)
        if (DIALOG_CLASS_KEYWORDS.any { clsLower.contains(it) }) return

        if (!me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this)) return

        val now = android.os.SystemClock.elapsedRealtime()
        if (now < suppressDetailUntilMs) {
            val expected = returningMac ?: return
            val root = rootInActiveWindow ?: return
            if (root.packageName?.toString() != packageName) return
            val texts = mutableListOf<String>()
            collectNodeTexts(root, texts, depth = 0)
            val content = texts.joinToString("\n").lowercase(java.util.Locale.ROOT)
            if (texts.isEmpty() || LIST_SCREEN_EXCLUDE_KEYWORDS.any { content.contains(it) } ||
                !matchKnownAirPods(texts).equals(expected, ignoreCase = true) ||
                DETAIL_SCREEN_KEYWORDS.none { content.contains(it) }) return
            returningMac = null
            pendingClickedAirPodsMac = null
            performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }
        if (now < reenterCooldownUntilMs || now - lastRedirectedAtMs < 1_200L) return

        val isKnownDetailActivity = clsLower.contains("deviceprofiles") ||
            clsLower.contains("devicedetail") ||
            clsLower.contains("bluetoothdevice") ||
            clsLower.contains("subsettings")

        // Fast path: user just tapped `(i)` on a known AirPods row and a detail Activity opened.
        val pendingMac = pendingClickedAirPodsMac?.takeIf { now - pendingClickedAtMs <= 2_500L }
        if (pendingMac != null && isKnownDetailActivity) {
            val texts = mutableListOf<String>()
            collectNodeTexts(rootInActiveWindow, texts, depth = 0)
            val joinedLower = texts.joinToString("\n").lowercase(java.util.Locale.ROOT)
            if (LIST_SCREEN_EXCLUDE_KEYWORDS.none { joinedLower.contains(it) }) {
                pendingClickedAirPodsMac = null
                launchColorOsSettingsForMac(pendingMac, reason = "click+$className")
                return
            }
        }

        detailRedirectRunnable?.let { pairingHandler.removeCallbacks(it) }
        checkBluetoothDetailAttempt(attempt = 0, className = className)
    }

    private fun checkBluetoothDetailAttempt(attempt: Int, className: String) {
        if (attempt > 7) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < suppressDetailUntilMs || now < reenterCooldownUntilMs) return

        val root = rootInActiveWindow
        val rootPkg = root?.packageName?.toString()
        // If our own ColorOS 17 screen or native MyDevices already opened (e.g. via Xposed), stop immediately.
        if (rootPkg == packageName || rootPkg == "com.heytap.mydevices") {
            pendingClickedAirPodsMac = null
            return
        }
        if (root == null || rootPkg !in BLUETOOTH_SETTINGS_PACKAGES) {
            scheduleDetailAttempt(attempt + 1, className)
            return
        }

        val texts = mutableListOf<String>()
        collectNodeTexts(root, texts, depth = 0)
        if (texts.isEmpty()) {
            scheduleDetailAttempt(attempt + 1, className)
            return
        }

        val joinedLower = texts.joinToString("\n").lowercase(java.util.Locale.ROOT)
        val pendingMac = pendingClickedAirPodsMac?.takeIf { now - pendingClickedAtMs <= 2_500L }

        // Exclude main Bluetooth list pages (which also list the AirPods' name alongside other devices).
        // If we just tracked an AirPods `(i)` tap, retry briefly in case the outgoing list window
        // hasn't yielded `rootInActiveWindow` to the incoming detail window yet.
        if (LIST_SCREEN_EXCLUDE_KEYWORDS.any { joinedLower.contains(it) }) {
            if (pendingMac != null && attempt < 5) {
                scheduleDetailAttempt(attempt + 1, className)
            }
            return
        }

        // If user just clicked `(i)` on a known AirPods row, accept as soon as we're off the list screen
        val looksLikeDetail = DETAIL_SCREEN_KEYWORDS.any { joinedLower.contains(it) } ||
            className.contains("DeviceProfiles", ignoreCase = true) ||
            className.contains("DeviceDetail", ignoreCase = true)

        if (!looksLikeDetail && pendingMac == null) {
            scheduleDetailAttempt(attempt + 1, className)
            return
        }

        val matchedMac = matchKnownAirPods(texts) ?: pendingMac
        if (matchedMac != null) {
            pendingClickedAirPodsMac = null
            launchColorOsSettingsForMac(matchedMac, reason = "window=$className,attempt=$attempt")
            return
        }

        if (attempt == 7) {
            Log.d("AccessibilityService", "Bluetooth detail check gave up on $className (texts=${texts.take(8)})")
        }
        scheduleDetailAttempt(attempt + 1, className)
    }

    private fun launchColorOsSettingsForMac(mac: String, reason: String) {
        lastRedirectedAtMs = android.os.SystemClock.elapsedRealtime()
        val normalized = mac.uppercase(java.util.Locale.ROOT)
        Log.i(
            "AccessibilityService",
            "Non-Root Bluetooth (i) redirect -> ColorOsAirPodsSettingsActivity ($normalized, $reason)"
        )
        val intent = Intent(
            this,
            me.kavishdevar.librepods.presentation.activities.ColorOsAirPodsSettingsActivity::class.java
        ).apply {
            putExtra("address", normalized)
                val token = java.util.UUID.randomUUID().toString()
                redirect = Triple(token, normalized, android.os.SystemClock.elapsedRealtime() + 5_000L)
                putExtra("redirect_token", token)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.w("AccessibilityService", "Failed to launch ColorOsAirPodsSettingsActivity", it) }
    }

    private fun scheduleDetailAttempt(nextAttempt: Int, className: String) {
        val r = Runnable { checkBluetoothDetailAttempt(nextAttempt, className) }
        detailRedirectRunnable = r
        pairingHandler.postDelayed(r, 80L)
    }

    private fun collectNodeTexts(
        node: android.view.accessibility.AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int
    ) {
        if (node == null || depth > 14 || out.size >= 80) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        for (i in 0 until node.childCount) {
            collectNodeTexts(node.getChild(i), out, depth + 1)
        }
    }

    /**
     * Attempts to click the positive button of the pairing dialog.
     *
     * At `TYPE_WINDOW_STATE_CHANGED`, the node tree is often still empty — therefore this
     * check is repeated every 300 ms for a total of ~2 s.
     *
     * Intentionally does not check the class name: ColorOS and other OEMs name their
     * pairing dialog differently than AOSP.
     */
    private fun confirmPairing(window: Int, pkg: String) {
        val expected = pairingName ?: return
        if (android.os.SystemClock.elapsedRealtime() > pairingDeadline) return
        val root = rootInActiveWindow ?: return
        if (root.windowId != window || root.packageName?.toString() != pkg) return
        val labels = mutableListOf<String>()
        collectNodeTexts(root, labels, 0)
        if (labels.none { it.contains(expected, ignoreCase = true) }) return
        val button = root.findAccessibilityNodeInfosByViewId("android:id/button1").singleOrNull() ?: return
        if (button.windowId != window || !button.isVisibleToUser || !button.isEnabled ||
            !button.isClickable || button.text?.toString()?.trim()?.lowercase() !in setOf("pair", "koppeln")) return
        if (autoConfirmPairing && button.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
            autoConfirmPairing = false
        }
    }

    private fun isPairingDialog(event: AccessibilityEvent): Boolean {
        val cls = event.className?.toString() ?: return false
        return cls.contains("BluetoothPairing", ignoreCase = true) ||
            cls.contains("bluetooth", ignoreCase = true) && cls.contains("pair", ignoreCase = true)
    }

    override fun onInterrupt() {}

    fun clickNotificationAction(keywords: List<String>): Boolean {
        return try {
            val rootNode = rootInActiveWindow ?: return false
            searchAndClickNode(rootNode, keywords)
        } catch (e: Exception) {
            Log.e("AccessibilityService", "Error clicking notification action", e)
            false
        }
    }

    private fun searchAndClickNode(node: android.view.accessibility.AccessibilityNodeInfo, keywords: List<String>): Boolean {
        val text = node.text?.toString()?.lowercase() ?: ""
        val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""

        for (kw in keywords) {
            val key = kw.lowercase()
            if (text.contains(key) || contentDesc.contains(key)) {
                if (node.isClickable) {
                    val clicked = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                    Log.i("AccessibilityService", "Clicked node for '$text' -> $clicked")
                    if (clicked) return true
                }
                var parent = node.parent
                while (parent != null) {
                    if (parent.isClickable) {
                        val clicked = parent.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                        Log.i("AccessibilityService", "Clicked parent node for '$text' -> $clicked")
                        if (clicked) return true
                    }
                    parent = parent.parent
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (searchAndClickNode(child, keywords)) return true
        }
        return false
    }

    private fun isCameraPackage(packageName: String): Boolean =
        cameraPackages.contains(packageName) || packageName.contains("camera", ignoreCase = true)

    private fun isTransientCameraOverlay(packageName: String, className: String): Boolean {
        if (packageName == "com.android.systemui" ||
            packageName == "android" ||
            packageName == this.packageName ||
            packageName == "com.oplus.gesture" ||
            packageName == "com.oplus.exsystemservice" ||
            packageName == "com.oplus.uxdesign" ||
            packageName == "com.coloros.floatassistant" ||
            packageName == "com.heytap.mydevices" ||
            packageName.contains("inputmethod", ignoreCase = true) ||
            packageName.contains("keyboard", ignoreCase = true) ||
            packageName.contains("gboard", ignoreCase = true)
        ) {
            return true
        }
        return DIALOG_CLASS_KEYWORDS.any { className.contains(it, ignoreCase = true) }
    }

    fun currentCameraPackage(): String? {
        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        return rootPkg?.takeIf { isCameraPackage(it) }
    }

    fun isForegroundCameraActive(): Boolean {
        val active = currentCameraPackage() != null
        if (active && !isCameraOpen.value) {
            isCameraOpen.value = true
        }
        return active || isCameraOpen.value
    }

    fun triggerCameraShutterFallback(): Boolean {
        return try {
            val rootNode = rootInActiveWindow ?: return false
            searchAndClickShutterNode(rootNode)
        } catch (e: Exception) {
            Log.e("AccessibilityService", "Error triggering camera shutter fallback", e)
            false
        }
    }

    private fun searchAndClickShutterNode(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""
        val isShutter = viewId.contains("shutter") ||
            viewId.contains("camera_capture") ||
            viewId.contains("capture_button") ||
            viewId.contains("btn_capture") ||
            viewId.contains("record_button") ||
            viewId.contains("video_record") ||
            viewId.contains("take_photo") ||
            viewId.contains("take_picture") ||
            viewId.contains("main_shutter") ||
            viewId.contains("control_panel_shutter") ||
            contentDesc.contains("shutter") ||
            contentDesc.contains("auslöser") ||
            contentDesc.contains("auslösen") ||
            contentDesc.contains("take photo") ||
            contentDesc.contains("take picture") ||
            contentDesc.contains("foto aufnehmen") ||
            contentDesc.contains("video aufnehmen") ||
            contentDesc.contains("start recording") ||
            contentDesc.contains("stop recording") ||
            contentDesc.contains("aufnahme starten") ||
            contentDesc.contains("aufnahme stoppen")

        if (isShutter && node.isVisibleToUser) {
            if (node.isClickable && node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                Log.i("AccessibilityService", "Clicked camera shutter node (id=$viewId, desc=$contentDesc)")
                return true
            }
            var parent = node.parent
            while (parent != null) {
                if (parent.isClickable && parent.isVisibleToUser &&
                    parent.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    Log.i("AccessibilityService", "Clicked camera shutter parent (id=$viewId, desc=$contentDesc)")
                    return true
                }
                parent = parent.parent
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (searchAndClickShutterNode(child)) return true
        }
        return false
    }

    override fun onUnbind(intent: Intent?): Boolean {
        hideVolumeOverlay()
        instance.value = null
        isCameraOpen.value = false
        return super.onUnbind(intent)
    }
}
