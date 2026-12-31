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

package me.kavishdevar.librepods.presentation.widgets

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.widget.RemoteViews
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.services.LibrePodsService

/**
 * 4x1 COUI 17 Battery widget with rounded-cap progress rings and DayNight COUI styling.
 */
class CouiBatteryWidget : AppWidgetProvider() {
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
        val openActivityIntent = CouiWidgetRenderer.buildOpenSettingsIntent(context, null, 1101)
        for (appWidgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.coui_battery_widget).apply {
                setOnClickPendingIntent(R.id.coui_battery_widget, openActivityIntent)
            }
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
