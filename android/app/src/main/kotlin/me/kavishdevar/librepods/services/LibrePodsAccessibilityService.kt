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
         * Wenn `true`, bestätigt der Dienst den System-Pairing-Dialog automatisch.
         *
         * Wird nur gesetzt, während die Proximity-Karte ein Pairing eingeleitet hat – sonst
         * würden auch fremde Kopplungsanfragen ungefragt bestätigt.
         */
        @Volatile
        var autoConfirmPairing = false

        /**
         * Beschriftungen der **Kopplungs**-Schaltfläche.
         *
         * Bewusst ohne „allow“/„zulassen“/„ok“/„ja“: der Dialog zeigt zusätzlich die
         * PBAP-Abfrage („Zugriff auf Kontakte und Anrufliste“). Diese Knoten stehen im Baum
         * **vor** „Pair“, ein generisches Stichwort bestätigt also die falsche Schaltfläche.
         */
        val PAIRING_BUTTON_KEYWORDS = listOf(
            "pair", "koppeln", "verbinden", "bestätigen", "bestatigen"
        )

        val cameraPackages = mutableSetOf(
            "com.google.android.GoogleCamera",
            "com.sec.android.app.camera",
            "com.android.camera",
            "com.oppo.camera",
            "com.motorola.camera2",
            "org.codeaurora.snapcam"
        )
    }

    private val pairingHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance.value = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val packageName = event.packageName?.toString() ?: return
                val isCamera = cameraPackages.contains(packageName) || packageName.contains("camera", ignoreCase = true)
                isCameraOpen.value = isCamera

                if (autoConfirmPairing) {
                    Log.i("AccessibilityService", "Pairing-Kandidat: pkg=$packageName cls=${event.className}")

                    // Eigene Karte schliessen: sie liegt als Accessibility-Overlay ueber dem
                    // System-Dialog und verdeckt dessen Schaltflaechen.
                    runCatching {
                        (application as? me.kavishdevar.librepods.LibrePodsApplication)
                            ?.proximityCardWindow?.close()
                    }

                    confirmPairingAttempt(0)
                }
            }
        } catch (e: Exception) {
            Log.e("OptionalAccessibility", "Error handling accessibility event", e)
        }
    }

    /**
     * Versucht wiederholt, die positive Schaltfläche des Pairing-Dialogs zu treffen.
     *
     * Beim `TYPE_WINDOW_STATE_CHANGED` ist der Node-Baum oft noch leer – deshalb wird
     * mehrfach im Abstand von 300 ms nachgesehen, insgesamt ~2 s lang.
     *
     * Es wird bewusst nicht auf den Klassennamen geprüft: ColorOS und andere OEMs
     * benennen ihren Pairing-Dialog anders als AOSP.
     */
    private fun confirmPairingAttempt(attempt: Int) {
        if (attempt > 6 || !autoConfirmPairing) return
        val root = rootInActiveWindow

        // 1) Bevorzugt die Standard-ID – sprachunabhängig.
        if (root != null && clickPositiveButton(root)) {
            Log.i("AccessibilityService", "Pairing-Dialog bestätigt via button1 (Versuch $attempt)")
            autoConfirmPairing = false
            return
        }

        // 2) OEM-Dialoge (ColorOS: com.oplus.wirelesssettings) nutzen eigene IDs.
        //    Deshalb zusätzlich über den Beschriftungstext suchen.
        if (root != null && clickNotificationAction(PAIRING_BUTTON_KEYWORDS)) {
            Log.i("AccessibilityService", "Pairing-Dialog bestätigt via Text (Versuch $attempt)")
            autoConfirmPairing = false
            return
        }

        pairingHandler.postDelayed({ confirmPairingAttempt(attempt + 1) }, 300)

        // Beim letzten Versuch die klickbaren Knoten protokollieren, damit wir sehen,
        // wie die Schaltfläche auf diesem Gerät wirklich heisst.
        if (attempt == 6) dumpClickableNodes(root, 0)
    }

    private fun dumpClickableNodes(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
        if (node == null || depth > 12) return
        if (node.isClickable) {
            Log.i(
                "AccessibilityService",
                "  klickbar: id=${node.viewIdResourceName} text='${node.text}' " +
                    "desc='${node.contentDescription}'"
            )
        }
        for (i in 0 until node.childCount) dumpClickableNodes(node.getChild(i), depth + 1)
    }

    /** Erkennt den Bluetooth-Kopplungsdialog (Klasse enthält „BluetoothPairing“). */
    private fun isPairingDialog(event: AccessibilityEvent): Boolean {
        val cls = event.className?.toString() ?: return false
        return cls.contains("BluetoothPairing", ignoreCase = true) ||
            cls.contains("bluetooth", ignoreCase = true) && cls.contains("pair", ignoreCase = true)
    }

    /**
     * Klickt die positive Schaltfläche des Dialogs.
     *
     * Bewusst über die **Ressourcen-ID** `android:id/button1` statt über den Text: der
     * Dialog ist lokalisiert („Koppeln“, „Pair“, „Verbinden“ …), die ID ist es nicht.
     */
    private fun clickPositiveButton(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        if (node.viewIdResourceName == "android:id/button1" && node.isClickable) {
            if (node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (clickPositiveButton(child)) return true
        }
        return false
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

    override fun onUnbind(intent: Intent?): Boolean {
        instance.value = null
        isCameraOpen.value = false
        return super.onUnbind(intent)
    }
}
