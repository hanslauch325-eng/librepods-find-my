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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import me.kavishdevar.librepods.LibrePodsApplication

/**
 * Verarbeitet Direkt-Aktionen aus der „Zurückgelassen“-Benachrichtigung:
 * - [ACTION_IGNORE_LOCATION]: Speichert `lastSeenLocation` (+ optionales WLAN) direkt als
 *   neue Safe Zone, zeigt eine kurze Bestätigung und schließt die Benachrichtigung.
 */
class LeftBehindActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_IGNORE_LOCATION = "me.kavishdevar.librepods.action.LEFT_BEHIND_IGNORE_LOCATION"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_IGNORE_LOCATION) return
        val monitor = (context.applicationContext as? LibrePodsApplication)?.leftBehindMonitor
            ?: LeftBehindMonitor(context.applicationContext)
        val saved = monitor.ignoreLastSeenLocationAsSafeZone()
        val msg = if (saved != null) {
            "Ort als Safe Zone „${saved.name}“ gespeichert"
        } else {
            "Kein gespeicherter Ort vorhanden"
        }
        Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
    }
}
