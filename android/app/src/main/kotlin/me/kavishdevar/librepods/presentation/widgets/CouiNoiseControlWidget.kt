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
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.services.LibrePodsService
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * 4x1 COUI 17 Noise Control widget with circular COUI listening mode buttons.
 */
class CouiNoiseControlWidget : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == LibrePodsIntents.ACTION_SET_ANC_MODE) {
            val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
            val ancMode = intent.getIntExtra(LibrePodsIntents.Extras.ANC_MODE, -1)
            val service = LibrePodsService.instance
            if (service != null) {
                service.handleSetAncModeFromWidget(appWidgetId, ancMode)
            } else {
                val serviceIntent = Intent(context, LibrePodsService::class.java).apply {
                    action = LibrePodsIntents.ACTION_SET_ANC_MODE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                    putExtra(LibrePodsIntents.Extras.ANC_MODE, ancMode)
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
            val views = RemoteViews(context.packageName, R.layout.coui_listening_mode_widget)
            bindClickIntents(context, appWidgetId, views)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    companion object {
        fun bindClickIntents(context: Context, appWidgetId: Int, views: RemoteViews) {
            fun pendingForMode(mode: Int): PendingIntent {
                val intent = Intent(context, CouiNoiseControlWidget::class.java).apply {
                    action = LibrePodsIntents.ACTION_SET_ANC_MODE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                    putExtra(LibrePodsIntents.Extras.ANC_MODE, mode)
                }
                return PendingIntent.getBroadcast(
                    context,
                    10000 + appWidgetId * 10 + mode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            views.setOnClickPendingIntent(R.id.coui_widget_off_button, pendingForMode(1))
            views.setOnClickPendingIntent(R.id.coui_widget_anc_button, pendingForMode(2))
            views.setOnClickPendingIntent(R.id.coui_widget_transparency_button, pendingForMode(3))
            views.setOnClickPendingIntent(R.id.coui_widget_adaptive_button, pendingForMode(4))
        }
    }
}
