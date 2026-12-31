/*
    LibrePods - AirPods liberated from Apple's ecosystem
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

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.presentation.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.services.LibrePodsService
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * 2x2 COUI 17 Compact AirPods Card widget:
 * Product artwork, top-right one-tap ANC cycler (or Connect when disconnected),
 * device title + status dot, and compact L/R/Case COUI battery capsules.
 */
class CouiCompactWidget : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == LibrePodsIntents.ACTION_CYCLE_ANC_MODE) {
            val mac = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)
                ?.takeIf { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it.uppercase()) }
                ?.let { MacAddress(it.uppercase()) }
            val service = LibrePodsService.instance
            if (service != null) {
                service.handleCycleAncOrConnectFromWidget(mac)
            } else {
                val serviceIntent = Intent(context, LibrePodsService::class.java).apply {
                    action = LibrePodsIntents.ACTION_CYCLE_ANC_MODE
                    if (mac != null) putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, mac.value)
                }
                runCatching { context.startForegroundService(serviceIntent) }
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val service = LibrePodsService.instance
        if (service != null) {
            service.updateWidgets()
            return
        }
        for (appWidgetId in appWidgetIds) {
            val rv = RemoteViews(context.packageName, R.layout.coui_compact_widget).apply {
                setOnClickPendingIntent(
                    R.id.coui_compact_root,
                    CouiWidgetRenderer.buildOpenSettingsIntent(context, null, 3000 + appWidgetId)
                )
                bindActionIntent(context, appWidgetId, null, this)
            }
            appWidgetManager.updateAppWidget(appWidgetId, rv)
        }
    }

    companion object {
        fun bindActionIntent(
            context: Context,
            appWidgetId: Int,
            macAddress: String?,
            views: RemoteViews
        ) {
            val intent = Intent(context, CouiCompactWidget::class.java).apply {
                action = LibrePodsIntents.ACTION_CYCLE_ANC_MODE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                if (!macAddress.isNullOrBlank()) {
                    putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, macAddress)
                }
            }
            val pending = PendingIntent.getBroadcast(
                context,
                30000 + appWidgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.coui_compact_action_btn, pending)
        }
    }
}
