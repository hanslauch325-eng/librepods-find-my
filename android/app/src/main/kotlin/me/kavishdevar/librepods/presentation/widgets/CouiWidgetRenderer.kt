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
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.BatteryManager
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.database.widget.WidgetConfigEntity
import me.kavishdevar.librepods.findmy.CaseBatterySource
import me.kavishdevar.librepods.presentation.activities.ColorOsAirPodsSettingsActivity
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.services.LibrePodsService
import me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shared COUI 17 (ColorOS 16/17) rendering engine for all LibrePods home-screen widgets:
 * - [BatteryWidget] (4x1 COUI rounded-cap battery rings)
 * - [NoiseControlWidget] (4x1 COUI circular listening mode selector)
 * - [CouiControlCenterWidget] (4x2 COUI all-in-one AirPods dashboard card)
 * - [CouiCompactWidget] (2x2 COUI square mini card with one-tap ANC cycle / connect)
 */
object CouiWidgetRenderer {

    private data class ResolvedBatteries(
        val leftLevel: Int?,
        val leftCharging: Boolean,
        val rightLevel: Int?,
        val rightCharging: Boolean,
        val caseLevel: Int?,
        val caseCharging: Boolean
    )

    fun isDarkMode(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun buildOpenSettingsIntent(
        context: Context,
        macAddress: String?,
        requestCode: Int
    ): PendingIntent {
        val intent = if (ColorOsIntegrationPrefs.isEnabled(context)) {
            Intent(context, ColorOsAirPodsSettingsActivity::class.java).apply {
                if (!macAddress.isNullOrBlank()) {
                    putExtra("address", macAddress)
                }
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        } else {
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun updateAllWidgets(
        service: LibrePodsService,
        widgetConfigs: List<WidgetConfigEntity>
    ) {
        val appWidgetManager = AppWidgetManager.getInstance(service)
        val isDark = isDarkMode(service)

        // Classic widgets
        updateClassicBatteryWidgets(service, appWidgetManager)
        updateClassicNoiseControlWidgets(service, appWidgetManager, widgetConfigs)

        // COUI 17 widgets
        updateCouiBatteryWidgets(service, appWidgetManager, isDark)
        updateCouiNoiseControlWidgets(service, appWidgetManager, widgetConfigs)
        updateControlCenterWidgets(service, appWidgetManager, isDark)
        updateCompactWidgets(service, appWidgetManager, isDark)
    }

    private fun selectPrimaryAppleDevice(service: LibrePodsService): AppleDevice? {
        val all = service.devices.value.values.filterIsInstance<AppleDevice>()
        return all.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: all.firstOrNull { it.state.value.battery.any { b -> b.level in 1..100 } }
            ?: all.firstOrNull()
    }

    private fun resolveBatteries(service: LibrePodsService, device: AppleDevice?): ResolvedBatteries {
        val left = device?.state?.value?.battery?.find { it.component == BatteryComponent.LEFT }
        val right = device?.state?.value?.battery?.find { it.component == BatteryComponent.RIGHT }
        val liveCase = device?.state?.value?.battery?.find { it.component == BatteryComponent.CASE }
        val bestCase = (service.application as? LibrePodsApplication)
            ?.ownerKeepAliveManager?.bestExactCaseBattery()

        val resolvedCase: Battery? = when {
            liveCase != null &&
                liveCase.level in 1..100 &&
                liveCase.status != BatteryStatus.DISCONNECTED &&
                (bestCase == null || liveCase.timestamp >= bestCase.timestampMs) -> liveCase
            bestCase != null && bestCase.isExact -> Battery(
                component = BatteryComponent.CASE,
                level = bestCase.percent!!,
                status = if (bestCase.chargingStatus == BatteryStatus.DISCONNECTED) {
                    BatteryStatus.NOT_CHARGING
                } else {
                    bestCase.chargingStatus
                },
                source = if (bestCase.source == CaseBatterySource.AAP) {
                    BatterySource.AACP
                } else {
                    BatterySource.CASE_ADVERT
                },
                timestamp = bestCase.timestampMs
            )
            else -> liveCase
        }

        fun validLevel(b: Battery?): Int? = b?.takeIf {
            it.level in 1..100 && it.status != BatteryStatus.DISCONNECTED
        }?.level ?: b?.takeIf { it.level in 1..100 }?.level

        fun isCharging(b: Battery?): Boolean =
            b?.status == BatteryStatus.CHARGING || b?.status == BatteryStatus.OPTIMIZED_CHARGING

        return ResolvedBatteries(
            leftLevel = validLevel(left),
            leftCharging = isCharging(left),
            rightLevel = validLevel(right),
            rightCharging = isCharging(right),
            caseLevel = validLevel(resolvedCase),
            caseCharging = isCharging(resolvedCase)
        )
    }

    private fun updateClassicBatteryWidgets(
        service: LibrePodsService,
        appWidgetManager: AppWidgetManager
    ) {
        val ids = appWidgetManager.getAppWidgetIds(ComponentName(service, BatteryWidget::class.java))
        if (ids.isEmpty()) return

        val showPhone = service.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("show_phone_battery_in_widget", false)
        val device = selectPrimaryAppleDevice(service)
        val bat = resolveBatteries(service, device)
        val openIntent = buildOpenSettingsIntent(service, device?.macAddress?.value, requestCode = 1001)

        val rv = RemoteViews(service.packageName, R.layout.battery_widget).apply {
            setOnClickPendingIntent(R.id.battery_widget, openIntent)

            setTextViewText(R.id.left_battery_widget, bat.leftLevel?.let { "$it%" } ?: "")
            setProgressBar(R.id.left_battery_progress, 100, bat.leftLevel ?: 0, false)
            setViewVisibility(R.id.left_charging_icon, if (bat.leftCharging) View.VISIBLE else View.GONE)

            setTextViewText(R.id.right_battery_widget, bat.rightLevel?.let { "$it%" } ?: "")
            setProgressBar(R.id.right_battery_progress, 100, bat.rightLevel ?: 0, false)
            setViewVisibility(R.id.right_charging_icon, if (bat.rightCharging) View.VISIBLE else View.GONE)

            setTextViewText(R.id.case_battery_widget, bat.caseLevel?.let { "$it%" } ?: "")
            setProgressBar(R.id.case_battery_progress, 100, bat.caseLevel ?: 0, false)
            setViewVisibility(R.id.case_charging_icon, if (bat.caseCharging) View.VISIBLE else View.GONE)

            setViewVisibility(R.id.phone_battery_widget_container, if (showPhone) View.VISIBLE else View.GONE)
            if (showPhone) {
                val bm = service.getSystemService(BatteryManager::class.java)
                val phoneLevel = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
                val phoneCharging = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
                setTextViewText(R.id.phone_battery_widget, "$phoneLevel%")
                setViewVisibility(R.id.phone_charging_icon, if (phoneCharging) View.VISIBLE else View.GONE)
                setProgressBar(R.id.phone_battery_progress, 100, phoneLevel, false)
            }
        }
        appWidgetManager.updateAppWidget(ids, rv)
    }

    private fun updateClassicNoiseControlWidgets(
        service: LibrePodsService,
        appWidgetManager: AppWidgetManager,
        configs: List<WidgetConfigEntity>
    ) {
        val ids = appWidgetManager.getAppWidgetIds(ComponentName(service, NoiseControlWidget::class.java))
        if (ids.isEmpty()) return

        for (appWidgetId in ids) {
            val device = configs.find { it.appWidgetId == appWidgetId }
                ?.let { service.devices.value[it.macAddress] as? AppleDevice }
                ?: selectPrimaryAppleDevice(service)

            val ancStatus = device?.state?.value
                ?.controlStates?.get(ControlCommandIdentifier.LISTENING_MODE)
                ?.getOrNull(0)?.toInt()?.and(0xFF) ?: 0
            val allowOff = device?.state?.value
                ?.controlStates?.get(ControlCommandIdentifier.ALLOW_OFF_OPTION)
                ?.getOrNull(0) == 0x01.toByte()

            val rv = RemoteViews(service.packageName, R.layout.listening_mode_widget).apply {
                NoiseControlWidget.bindClickIntents(service, appWidgetId, this)
                setViewVisibility(R.id.widget_off_button, if (allowOff) View.VISIBLE else View.GONE)
                setInt(
                    R.id.widget_off_button,
                    "setBackgroundResource",
                    if (ancStatus == 1) R.drawable.shape_widget_button_start_checked else R.drawable.shape_widget_button_start
                )
                setInt(
                    R.id.widget_transparency_button,
                    "setBackgroundResource",
                    if (ancStatus == 3) {
                        if (allowOff) R.drawable.shape_widget_button_middle_checked else R.drawable.shape_widget_button_start_checked
                    } else {
                        if (allowOff) R.drawable.shape_widget_button_middle else R.drawable.shape_widget_button_start
                    }
                )
                setInt(
                    R.id.widget_adaptive_button,
                    "setBackgroundResource",
                    if (ancStatus == 4) R.drawable.shape_widget_button_middle_checked else R.drawable.shape_widget_button_middle
                )
                setInt(
                    R.id.widget_anc_button,
                    "setBackgroundResource",
                    if (ancStatus == 2) R.drawable.shape_widget_button_end_checked else R.drawable.shape_widget_button_end
                )
                setViewLayoutMargin(
                    R.id.widget_transparency_button,
                    RemoteViews.MARGIN_START,
                    if (allowOff) 2f else 12f,
                    android.util.TypedValue.COMPLEX_UNIT_DIP
                )
            }
            appWidgetManager.updateAppWidget(appWidgetId, rv)
        }
    }

    private fun updateCouiBatteryWidgets(
        service: LibrePodsService,
        appWidgetManager: AppWidgetManager,
        isDark: Boolean
    ) {
        val ids = appWidgetManager.getAppWidgetIds(ComponentName(service, CouiBatteryWidget::class.java))
        if (ids.isEmpty()) return

        val showPhone = service.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("show_phone_battery_in_widget", false)
        val device = selectPrimaryAppleDevice(service)
        val bat = resolveBatteries(service, device)
        val openIntent = buildOpenSettingsIntent(service, device?.macAddress?.value, requestCode = 1101)

        val rv = RemoteViews(service.packageName, R.layout.coui_battery_widget).apply {
            setOnClickPendingIntent(R.id.coui_battery_widget, openIntent)

            setTextViewText(R.id.coui_left_battery_text, bat.leftLevel?.let { "$it%" } ?: "--")
            setImageViewBitmap(
                R.id.coui_left_battery_ring,
                renderBatteryRingBitmap(service, bat.leftLevel, bat.leftCharging, isDark)
            )
            setViewVisibility(R.id.coui_left_charging_icon, if (bat.leftCharging) View.VISIBLE else View.GONE)

            setTextViewText(R.id.coui_right_battery_text, bat.rightLevel?.let { "$it%" } ?: "--")
            setImageViewBitmap(
                R.id.coui_right_battery_ring,
                renderBatteryRingBitmap(service, bat.rightLevel, bat.rightCharging, isDark)
            )
            setViewVisibility(R.id.coui_right_charging_icon, if (bat.rightCharging) View.VISIBLE else View.GONE)

            setTextViewText(R.id.coui_case_battery_text, bat.caseLevel?.let { "$it%" } ?: "--")
            setImageViewBitmap(
                R.id.coui_case_battery_ring,
                renderBatteryRingBitmap(service, bat.caseLevel, bat.caseCharging, isDark)
            )
            setViewVisibility(R.id.coui_case_charging_icon, if (bat.caseCharging) View.VISIBLE else View.GONE)

            setViewVisibility(R.id.coui_phone_battery_container, if (showPhone) View.VISIBLE else View.GONE)
            if (showPhone) {
                val bm = service.getSystemService(BatteryManager::class.java)
                val phoneLevel = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
                val phoneCharging = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
                setTextViewText(R.id.coui_phone_battery_text, "$phoneLevel%")
                setImageViewBitmap(
                    R.id.coui_phone_battery_ring,
                    renderBatteryRingBitmap(service, phoneLevel, phoneCharging, isDark)
                )
                setViewVisibility(R.id.coui_phone_charging_icon, if (phoneCharging) View.VISIBLE else View.GONE)
            }
        }
        appWidgetManager.updateAppWidget(ids, rv)
    }

    private fun updateCouiNoiseControlWidgets(
        service: LibrePodsService,
        appWidgetManager: AppWidgetManager,
        configs: List<WidgetConfigEntity>
    ) {
        val ids = appWidgetManager.getAppWidgetIds(ComponentName(service, CouiNoiseControlWidget::class.java))
        if (ids.isEmpty()) return

        for (appWidgetId in ids) {
            val device = configs.find { it.appWidgetId == appWidgetId }
                ?.let { service.devices.value[it.macAddress] as? AppleDevice }
                ?: selectPrimaryAppleDevice(service)

            val ancStatus = device?.state?.value
                ?.controlStates?.get(ControlCommandIdentifier.LISTENING_MODE)
                ?.getOrNull(0)?.toInt()?.and(0xFF) ?: 0
            val allowOff = device?.state?.value
                ?.controlStates?.get(ControlCommandIdentifier.ALLOW_OFF_OPTION)
                ?.getOrNull(0) == 0x01.toByte()

            val rv = RemoteViews(service.packageName, R.layout.coui_listening_mode_widget).apply {
                CouiNoiseControlWidget.bindClickIntents(service, appWidgetId, this)
                setViewVisibility(R.id.coui_widget_off_button, if (allowOff) View.VISIBLE else View.GONE)

                applyNoiseCircleState(
                    context = service,
                    rv = this,
                    circleId = R.id.coui_widget_anc_circle,
                    iconId = R.id.coui_widget_anc_icon,
                    labelId = R.id.coui_widget_anc_label,
                    selected = ancStatus == 2
                )
                applyNoiseCircleState(
                    context = service,
                    rv = this,
                    circleId = R.id.coui_widget_adaptive_circle,
                    iconId = R.id.coui_widget_adaptive_icon,
                    labelId = R.id.coui_widget_adaptive_label,
                    selected = ancStatus == 4
                )
                applyNoiseCircleState(
                    context = service,
                    rv = this,
                    circleId = R.id.coui_widget_transparency_circle,
                    iconId = R.id.coui_widget_transparency_icon,
                    labelId = R.id.coui_widget_transparency_label,
                    selected = ancStatus == 3
                )
                applyNoiseCircleState(
                    context = service,
                    rv = this,
                    circleId = R.id.coui_widget_off_circle,
                    iconId = R.id.coui_widget_off_icon,
                    labelId = R.id.coui_widget_off_label,
                    selected = ancStatus == 1
                )
            }
            appWidgetManager.updateAppWidget(appWidgetId, rv)
        }
    }

    private fun updateControlCenterWidgets(
        service: LibrePodsService,
        appWidgetManager: AppWidgetManager,
        isDark: Boolean
    ) {
        val ids = appWidgetManager.getAppWidgetIds(
            ComponentName(service, CouiControlCenterWidget::class.java)
        )
        if (ids.isEmpty()) return

        val device = selectPrimaryAppleDevice(service)
        val isConnected = device?.connectionState?.value == ConnectionState.CONNECTED
        val bat = resolveBatteries(service, device)
        val title = device?.metadata?.value?.name?.takeIf { it.isNotBlank() } ?: "AirPods"
        val ancStatus = device?.state?.value
            ?.controlStates?.get(ControlCommandIdentifier.LISTENING_MODE)
            ?.getOrNull(0)?.toInt()?.and(0xFF) ?: 0
        val allowOff = device?.state?.value
            ?.controlStates?.get(ControlCommandIdentifier.ALLOW_OFF_OPTION)
            ?.getOrNull(0) == 0x01.toByte()
        val anyInCase = device?.state?.value?.componentState?.any { it.status == ComponentStatus.IN_CASE } == true

        val artwork = renderArtworkBitmap(service, device, maxSizeDp = 68f)
        val barLeft = renderBatteryBarBitmap(service, bat.leftLevel, bat.leftCharging, isDark)
        val barRight = renderBatteryBarBitmap(service, bat.rightLevel, bat.rightCharging, isDark)
        val barCase = renderBatteryBarBitmap(service, bat.caseLevel, bat.caseCharging, isDark)

        for (appWidgetId in ids) {
            val openIntent = buildOpenSettingsIntent(service, device?.macAddress?.value, requestCode = 2000 + appWidgetId)
            val rv = RemoteViews(service.packageName, R.layout.coui_control_center_widget).apply {
                setOnClickPendingIntent(R.id.coui_cc_header, openIntent)
                CouiControlCenterWidget.bindClickIntents(service, appWidgetId, device?.macAddress?.value, this)

                if (artwork != null) {
                    setImageViewBitmap(R.id.coui_cc_artwork, artwork)
                } else {
                    setImageViewResource(R.id.coui_cc_artwork, R.drawable.img_airpods_pro_3_detail)
                }
                setTextViewText(R.id.coui_cc_title, title)

                if (isConnected) {
                    setViewVisibility(R.id.coui_cc_status_pill, View.VISIBLE)
                    setViewVisibility(R.id.coui_cc_connect_btn, View.GONE)
                    setImageViewResource(R.id.coui_cc_status_dot, R.drawable.coui_widget_dot_connected)
                    setTextViewText(
                        R.id.coui_cc_status_text,
                        service.getString(R.string.widget_status_connected)
                    )
                } else if (device != null) {
                    setViewVisibility(R.id.coui_cc_status_pill, View.GONE)
                    setViewVisibility(R.id.coui_cc_connect_btn, View.VISIBLE)
                } else {
                    setViewVisibility(R.id.coui_cc_status_pill, View.VISIBLE)
                    setViewVisibility(R.id.coui_cc_connect_btn, View.GONE)
                    setImageViewResource(R.id.coui_cc_status_dot, R.drawable.coui_widget_dot_disconnected)
                    setTextViewText(
                        R.id.coui_cc_status_text,
                        service.getString(if (anyInCase) R.string.widget_status_in_case else R.string.widget_status_disconnected)
                    )
                }

                setTextViewText(R.id.coui_cc_pct_left, bat.leftLevel?.let { "$it%" } ?: "--")
                setViewVisibility(R.id.coui_cc_bolt_left, if (bat.leftCharging) View.VISIBLE else View.GONE)
                setImageViewBitmap(R.id.coui_cc_bar_left, barLeft)

                setTextViewText(R.id.coui_cc_pct_right, bat.rightLevel?.let { "$it%" } ?: "--")
                setViewVisibility(R.id.coui_cc_bolt_right, if (bat.rightCharging) View.VISIBLE else View.GONE)
                setImageViewBitmap(R.id.coui_cc_bar_right, barRight)

                setTextViewText(R.id.coui_cc_pct_case, bat.caseLevel?.let { "$it%" } ?: "--")
                setViewVisibility(R.id.coui_cc_bolt_case, if (bat.caseCharging) View.VISIBLE else View.GONE)
                setImageViewBitmap(R.id.coui_cc_bar_case, barCase)

                setViewVisibility(R.id.coui_cc_off_button, if (allowOff) View.VISIBLE else View.GONE)
                applyNoiseCircleState(
                    service, this,
                    R.id.coui_cc_anc_circle, R.id.coui_cc_anc_icon, R.id.coui_cc_anc_label,
                    selected = isConnected && ancStatus == 2
                )
                applyNoiseCircleState(
                    service, this,
                    R.id.coui_cc_adaptive_circle, R.id.coui_cc_adaptive_icon, R.id.coui_cc_adaptive_label,
                    selected = isConnected && ancStatus == 4
                )
                applyNoiseCircleState(
                    service, this,
                    R.id.coui_cc_transparency_circle, R.id.coui_cc_transparency_icon, R.id.coui_cc_transparency_label,
                    selected = isConnected && ancStatus == 3
                )
                applyNoiseCircleState(
                    service, this,
                    R.id.coui_cc_off_circle, R.id.coui_cc_off_icon, R.id.coui_cc_off_label,
                    selected = isConnected && ancStatus == 1
                )
            }
            appWidgetManager.updateAppWidget(appWidgetId, rv)
        }
    }

    private fun updateCompactWidgets(
        service: LibrePodsService,
        appWidgetManager: AppWidgetManager,
        isDark: Boolean
    ) {
        val ids = appWidgetManager.getAppWidgetIds(
            ComponentName(service, CouiCompactWidget::class.java)
        )
        if (ids.isEmpty()) return

        val device = selectPrimaryAppleDevice(service)
        val isConnected = device?.connectionState?.value == ConnectionState.CONNECTED
        val bat = resolveBatteries(service, device)
        val title = device?.metadata?.value?.name?.takeIf { it.isNotBlank() } ?: "AirPods"
        val ancStatus = device?.state?.value
            ?.controlStates?.get(ControlCommandIdentifier.LISTENING_MODE)
            ?.getOrNull(0)?.toInt()?.and(0xFF) ?: 2
        val anyInCase = device?.state?.value?.componentState?.any { it.status == ComponentStatus.IN_CASE } == true

        val artwork = renderArtworkBitmap(service, device, maxSizeDp = 52f)
        val barLeft = renderBatteryBarBitmap(service, bat.leftLevel, bat.leftCharging, isDark, widthDp = 38f)
        val barRight = renderBatteryBarBitmap(service, bat.rightLevel, bat.rightCharging, isDark, widthDp = 38f)
        val barCase = renderBatteryBarBitmap(service, bat.caseLevel, bat.caseCharging, isDark, widthDp = 38f)

        val modeLabel = when (ancStatus) {
            1 -> service.getString(R.string.widget_short_off)
            2 -> service.getString(R.string.widget_short_anc)
            3 -> service.getString(R.string.widget_short_transparency)
            4 -> service.getString(R.string.widget_short_adaptive)
            else -> ""
        }
        val statusText = when {
            isConnected && modeLabel.isNotEmpty() ->
                "${service.getString(R.string.widget_status_connected)} · $modeLabel"
            isConnected -> service.getString(R.string.widget_status_connected)
            anyInCase -> service.getString(R.string.widget_status_in_case)
            else -> service.getString(R.string.widget_status_disconnected)
        }

        val onPrimaryColor = ContextCompat.getColor(service, R.color.coui_widget_on_primary)
        val labelPrimaryColor = ContextCompat.getColor(service, R.color.coui_widget_label_primary)

        for (appWidgetId in ids) {
            val openIntent = buildOpenSettingsIntent(service, device?.macAddress?.value, requestCode = 3000 + appWidgetId)
            val rv = RemoteViews(service.packageName, R.layout.coui_compact_widget).apply {
                setOnClickPendingIntent(R.id.coui_compact_root, openIntent)
                CouiCompactWidget.bindActionIntent(service, appWidgetId, device?.macAddress?.value, this)

                if (artwork != null) {
                    setImageViewBitmap(R.id.coui_compact_artwork, artwork)
                } else {
                    setImageViewResource(R.id.coui_compact_artwork, R.drawable.img_airpods_pro_3_detail)
                }

                if (isConnected) {
                    val iconRes = when (ancStatus) {
                        1 -> R.drawable.ic_noise_off
                        3 -> R.drawable.ic_transparency
                        4 -> R.drawable.ic_adaptive
                        else -> R.drawable.ic_noise_cancellation
                    }
                    setInt(
                        R.id.coui_compact_action_btn,
                        "setBackgroundResource",
                        if (ancStatus == 1) R.drawable.coui_widget_circle_inactive else R.drawable.coui_widget_circle_active
                    )
                    setImageViewResource(R.id.coui_compact_action_icon, iconRes)
                    setInt(
                        R.id.coui_compact_action_icon,
                        "setColorFilter",
                        if (ancStatus == 1) labelPrimaryColor else onPrimaryColor
                    )
                } else {
                    setInt(
                        R.id.coui_compact_action_btn,
                        "setBackgroundResource",
                        R.drawable.coui_widget_circle_inactive
                    )
                    setImageViewResource(R.id.coui_compact_action_icon, R.drawable.ic_coui_bluetooth)
                    setInt(R.id.coui_compact_action_icon, "setColorFilter", labelPrimaryColor)
                }

                setTextViewText(R.id.coui_compact_title, title)
                setImageViewResource(
                    R.id.coui_compact_status_dot,
                    if (isConnected) R.drawable.coui_widget_dot_connected else R.drawable.coui_widget_dot_disconnected
                )
                setTextViewText(R.id.coui_compact_status_text, statusText)

                setTextViewText(R.id.coui_compact_pct_left, bat.leftLevel?.let { "$it%" } ?: "--")
                setViewVisibility(R.id.coui_compact_bolt_left, if (bat.leftCharging) View.VISIBLE else View.GONE)
                setImageViewBitmap(R.id.coui_compact_bar_left, barLeft)

                setTextViewText(R.id.coui_compact_pct_right, bat.rightLevel?.let { "$it%" } ?: "--")
                setViewVisibility(R.id.coui_compact_bolt_right, if (bat.rightCharging) View.VISIBLE else View.GONE)
                setImageViewBitmap(R.id.coui_compact_bar_right, barRight)

                setTextViewText(R.id.coui_compact_pct_case, bat.caseLevel?.let { "$it%" } ?: "--")
                setViewVisibility(R.id.coui_compact_bolt_case, if (bat.caseCharging) View.VISIBLE else View.GONE)
                setImageViewBitmap(R.id.coui_compact_bar_case, barCase)
            }
            appWidgetManager.updateAppWidget(appWidgetId, rv)
        }
    }

    private fun applyNoiseCircleState(
        context: Context,
        rv: RemoteViews,
        circleId: Int,
        iconId: Int,
        labelId: Int,
        selected: Boolean
    ) {
        val onPrimary = ContextCompat.getColor(context, R.color.coui_widget_on_primary)
        val labelPrimary = ContextCompat.getColor(context, R.color.coui_widget_label_primary)
        val labelSecondary = ContextCompat.getColor(context, R.color.coui_widget_label_secondary)

        rv.setInt(
            circleId,
            "setBackgroundResource",
            if (selected) R.drawable.coui_widget_circle_active else R.drawable.coui_widget_circle_inactive
        )
        rv.setInt(iconId, "setColorFilter", if (selected) onPrimary else labelPrimary)
        rv.setTextColor(labelId, if (selected) labelPrimary else labelSecondary)
    }

    private fun couiBatteryColor(percent: Int?, isCharging: Boolean, isDark: Boolean): Int {
        val level = percent ?: return 0
        return when {
            isCharging || level > 20 -> if (isDark) 0xFF24B232.toInt() else 0xFF00BD13.toInt()
            level > 10 -> if (isDark) 0xFFF08222.toInt() else 0xFFFF7700.toInt()
            else -> if (isDark) 0xFFFF6C61.toInt() else 0xFFDB382C.toInt()
        }
    }

    /**
     * Renders a crisp anti-aliased COUI circular battery progress ring with rounded stroke caps.
     */
    fun renderBatteryRingBitmap(
        context: Context,
        percent: Int?,
        isCharging: Boolean,
        isDark: Boolean,
        sizeDp: Float = 46f
    ): Bitmap {
        val density = context.resources.displayMetrics.density
        val sizePx = max(64, (sizeDp * density).roundToInt())
        val strokePx = 4.2f * density
        val inset = strokePx / 2f + 1.5f

        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val rect = RectF(inset, inset, sizePx - inset, sizePx - inset)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = if (isDark) 0x24FFFFFF else 0x16000000
        }
        canvas.drawOval(rect, trackPaint)

        val clamped = percent?.coerceIn(0, 100) ?: 0
        if (clamped > 0) {
            val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokePx
                strokeCap = Paint.Cap.ROUND
                color = couiBatteryColor(clamped, isCharging, isDark)
            }
            val sweep = (360f * clamped / 100f).coerceAtLeast(8f)
            canvas.drawArc(rect, -90f, sweep, false, arcPaint)
        }
        return bmp
    }

    /**
     * Renders a smooth COUI pill-shaped horizontal battery bar with rounded ends.
     */
    fun renderBatteryBarBitmap(
        context: Context,
        percent: Int?,
        isCharging: Boolean,
        isDark: Boolean,
        widthDp: Float = 56f,
        heightDp: Float = 4.5f
    ): Bitmap {
        val density = context.resources.displayMetrics.density
        val widthPx = max(48, (widthDp * density).roundToInt())
        val heightPx = max(8, (heightDp * density).roundToInt())
        val radius = heightPx / 2f

        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDark) 0x26FFFFFF else 0x18000000
        }
        canvas.drawRoundRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), radius, radius, trackPaint)

        val clamped = percent?.coerceIn(0, 100) ?: 0
        if (clamped > 0) {
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = couiBatteryColor(clamped, isCharging, isDark)
            }
            val fillWidth = (widthPx * (clamped / 100f)).coerceAtLeast(heightPx.toFloat())
            canvas.drawRoundRect(0f, 0f, fillWidth, heightPx.toFloat(), radius, radius, fillPaint)
        }
        return bmp
    }

    private fun renderArtworkBitmap(
        context: Context,
        device: AppleDevice?,
        maxSizeDp: Float
    ): Bitmap? {
        val model = device?.metadata?.value?.model ?: AirPodsModel.AIRPODS_PRO_3
        @DrawableRes val resId = if (model == AirPodsModel.AIRPODS_PRO_3) {
            R.drawable.img_airpods_pro_3_detail
        } else {
            AirPodsSpecs.getSpec(model).primaryImageRes
        }
        val density = context.resources.displayMetrics.density
        val targetPx = max(96, (maxSizeDp * density).roundToInt())

        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeResource(context.resources, resId, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return@runCatching null

            var sampleSize = 1
            while (maxDim / (sampleSize * 2) >= targetPx) {
                sampleSize *= 2
            }
            val decoded = BitmapFactory.decodeResource(
                context.resources,
                resId,
                BitmapFactory.Options().apply { inSampleSize = sampleSize }
            ) ?: return@runCatching null

            val scale = targetPx.toFloat() / max(decoded.width, decoded.height).toFloat()
            if (scale < 1f) {
                val scaled = Bitmap.createScaledBitmap(
                    decoded,
                    max(1, (decoded.width * scale).roundToInt()),
                    max(1, (decoded.height * scale).roundToInt()),
                    true
                )
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }
        }.getOrNull()
    }
}
