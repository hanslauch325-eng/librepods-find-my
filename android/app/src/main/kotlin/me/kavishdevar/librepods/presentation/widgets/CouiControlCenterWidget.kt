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
 * 4x2 COUI 17 AirPods Control Center widget:
 * Live AirPods artwork, connection state / one-tap Connect pill, L/R/Case battery capsules,
 * and direct COUI circular Noise Control buttons.
 */
class CouiControlCenterWidget : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            LibrePodsIntents.ACTION_SET_ANC_MODE -> {
                val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
                val ancMode = intent.getIntExtra(LibrePodsIntents.Extras.ANC_MODE, -1)
                val mac = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)
                    ?.takeIf { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it.uppercase()) }
                    ?.let { MacAddress(it.uppercase()) }
                val service = LibrePodsService.instance
                if (service != null) {
                    service.handleSetAncModeFromWidget(appWidgetId, ancMode, mac)
                } else {
                    val serviceIntent = Intent(context, LibrePodsService::class.java).apply {
                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        putExtra(LibrePodsIntents.Extras.ANC_MODE, ancMode)
                        if (mac != null) putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, mac.value)
                    }
                    runCatching { context.startForegroundService(serviceIntent) }
                }
                return
            }

            LibrePodsIntents.ACTION_CONNECT -> {
                val mac = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)
                    ?.takeIf { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it.uppercase()) }
                    ?.let { MacAddress(it.uppercase()) }
                val service = LibrePodsService.instance
                if (service != null) {
                    service.handleConnectFromWidget(mac)
                } else {
                    val serviceIntent = Intent(context, LibrePodsService::class.java).apply {
                        action = LibrePodsIntents.ACTION_CONNECT
                        if (mac != null) putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, mac.value)
                    }
                    runCatching { context.startForegroundService(serviceIntent) }
                }
                return
            }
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
            val rv = RemoteViews(context.packageName, R.layout.coui_control_center_widget).apply {
                setOnClickPendingIntent(
                    R.id.coui_cc_header,
                    CouiWidgetRenderer.buildOpenSettingsIntent(context, null, 2000 + appWidgetId)
                )
                bindClickIntents(context, appWidgetId, null, this)
            }
            appWidgetManager.updateAppWidget(appWidgetId, rv)
        }
    }

    companion object {
        fun bindClickIntents(
            context: Context,
            appWidgetId: Int,
            macAddress: String?,
            views: RemoteViews
        ) {
            fun ancPending(mode: Int): PendingIntent {
                val intent = Intent(context, CouiControlCenterWidget::class.java).apply {
                    action = LibrePodsIntents.ACTION_SET_ANC_MODE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                    putExtra(LibrePodsIntents.Extras.ANC_MODE, mode)
                    if (!macAddress.isNullOrBlank()) {
                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, macAddress)
                    }
                }
                return PendingIntent.getBroadcast(
                    context,
                    20000 + appWidgetId * 10 + mode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            val connectIntent = Intent(context, CouiControlCenterWidget::class.java).apply {
                action = LibrePodsIntents.ACTION_CONNECT
                if (!macAddress.isNullOrBlank()) {
                    putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, macAddress)
                }
            }
            val connectPending = PendingIntent.getBroadcast(
                context,
                25000 + appWidgetId,
                connectIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            views.setOnClickPendingIntent(R.id.coui_cc_connect_btn, connectPending)
            views.setOnClickPendingIntent(R.id.coui_cc_off_button, ancPending(1))
            views.setOnClickPendingIntent(R.id.coui_cc_anc_button, ancPending(2))
            views.setOnClickPendingIntent(R.id.coui_cc_transparency_button, ancPending(3))
            views.setOnClickPendingIntent(R.id.coui_cc_adaptive_button, ancPending(4))
        }
    }
}
