package me.kavishdevar.librepods.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.activities.ColorOsAirPodsSettingsActivity
import me.kavishdevar.librepods.presentation.activities.ColorOsFeatureActivity
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.workout.HeartRateZone
import me.kavishdevar.librepods.workout.WorkoutState
import me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs
import java.util.Locale

/**
 * Non-Root Android 16+ Live Updates (Promoted Ongoing Notifications) styled to match
 * ColorOS 17's native Fluid Cloud / Live Alerts for:
 * 1. AirPods Connected capsule + expanded card (AirPods icon + battery % pill, device name,
 *    L/R battery subtitle, and green circular battery ring largeIcon).
 * 2. Workout Live Alert capsule + expanded card (red heart icon + "<bpm> BPM" pill, live BPM
 *    title, live chronometer timer, Min/Avg/Max BPM summary, HR zone ProgressStyle bar, and
 *    Pause/Resume + End actions).
 */
class ColorOsLiveUpdateManager(private val context: Context) {
    companion object {
        private const val TAG = "ColorOsLiveUpdate"
        private const val LEGACY_CONNECTED_CHANNEL_ID = "coloros_connected_live_update"
        private const val LEGACY_WORKOUT_CHANNEL_ID = "workout_live"
        const val CONNECTED_CHANNEL_ID = "coloros_connected_live_update_v2"
        const val CONNECTED_NOTIFICATION_ID = 4102
        const val WORKOUT_CHANNEL_ID = "workout_live_v2"
        const val WORKOUT_NOTIFICATION_ID = 3
        private const val CONNECTED_AUTO_DISMISS_MS = 7_500L
        private const val HEART_RED = 0xFFFF3B30.toInt()
        private const val BATTERY_GREEN = 0xFF7CE83A.toInt()
        private const val BATTERY_YELLOW = 0xFFFFCC00.toInt()
        private const val BATTERY_RED = 0xFFFF3B30.toInt()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var dismissConnectedRunnable: Runnable? = null

    @Volatile
    private var activeConnectedMac: String? = null

    private val notificationManager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    fun isConnectedLiveUpdateActive(mac: String): Boolean =
        activeConnectedMac.equals(mac, ignoreCase = true)

    private fun canUseAndroid16LiveUpdates(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            notificationManager.areNotificationsEnabled() && notificationManager.canPostPromotedNotifications() &&
            notificationManager.getNotificationChannel(CONNECTED_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun ensureConnectedChannel() {
        runCatching { notificationManager.deleteNotificationChannel(LEGACY_CONNECTED_CHANNEL_ID) }
        if (notificationManager.getNotificationChannel(CONNECTED_CHANNEL_ID) == null) {
            val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
            // IMPORTANCE_DEFAULT promotes directly into the compact Fluid Cloud pill without
            // popping open as an expanded heads-up banner.
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CONNECTED_CHANNEL_ID,
                    if (isDe) "AirPods Verbunden (Live Update)" else "AirPods Connected (Live Update)",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = if (isDe) {
                        "Zeigt beim Verbinden der AirPods eine kompakte Live-Update-Pille im ColorOS-17-Stil an."
                    } else {
                        "Shows a compact ColorOS 17 style Live Update pill when AirPods connect."
                    }
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
    }

    private fun ensureWorkoutChannel() {
        runCatching { notificationManager.deleteNotificationChannel(LEGACY_WORKOUT_CHANNEL_ID) }
        if (notificationManager.getNotificationChannel(WORKOUT_CHANNEL_ID) == null) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    WORKOUT_CHANNEL_ID,
                    context.getString(R.string.workout),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = context.getString(R.string.workout_notification_channel_description)
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
    }

    /**
     * Posts (or refreshes) the Non-Root AirPods Connected Live Update matching ColorOS 17 Fluid Cloud.
     */
    fun showConnected(device: AppleDevice, refreshOnly: Boolean = false): Boolean {
        if (!canUseAndroid16LiveUpdates()) return false
        val mac = device.macAddress.value.uppercase(Locale.ROOT)
        if (refreshOnly && !isConnectedLiveUpdateActive(mac)) return false

        ensureConnectedChannel()

        val state = device.state.value
        val metadata = device.metadata.value
        val batteries = state.battery.associateBy { it.component }
        fun validLevel(c: BatteryComponent) =
            batteries[c]?.takeIf { it.level in 1..100 && it.status != BatteryStatus.DISCONNECTED }?.level
        val left = validLevel(BatteryComponent.LEFT)
        val right = validLevel(BatteryComponent.RIGHT)
        val caseBat = validLevel(BatteryComponent.CASE)
        val budLevels = listOfNotNull(left, right)
        val mainBattery = budLevels.minOrNull() ?: caseBat ?: -1
        val isCharging = batteries[BatteryComponent.LEFT]?.status == BatteryStatus.CHARGING ||
            batteries[BatteryComponent.RIGHT]?.status == BatteryStatus.CHARGING

        val name = metadata.name.ifBlank {
            runCatching { device.bluetoothDevice.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "AirPods"
        }
        val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
        val subtitle = when {
            left != null && right != null -> if (isDe) "Links $left%, Rechts $right%" else "Left $left%, Right $right%"
            left != null -> if (isDe) "Links $left%" else "Left $left%"
            right != null -> if (isDe) "Rechts $right%" else "Right $right%"
            caseBat != null -> "Case $caseBat%"
            else -> if (isDe) "Verbunden" else "Connected"
        }

        val ringColor = when {
            mainBattery in 1..15 -> BATTERY_RED
            mainBattery in 16..25 -> BATTERY_YELLOW
            else -> BATTERY_GREEN
        }

        val openIntent = PendingIntent.getActivity(
            context,
            4102,
            Intent(context, ColorOsAirPodsSettingsActivity::class.java).apply {
                putExtra("address", mac)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val spec = AirPodsSpecs.getSpec(
            metadata.model.takeIf { it != AirPodsModel.UNKNOWN } ?: AirPodsModel.AIRPODS_PRO_3
        )
        val modelResId = spec.primaryImageRes
        val modelSmallIcon = renderModelSmallIcon(modelResId)
        val modelLargeBitmap = renderModelLargeIconBitmap(modelResId)

        val builder = Notification.Builder(context, CONNECTED_CHANNEL_ID)
            .apply {
                if (modelSmallIcon != null) setSmallIcon(modelSmallIcon) else setSmallIcon(R.drawable.ic_airpods_pill)
            }
            .setColor(ringColor)
            .setContentTitle(name)
            .setContentText(subtitle)
            .setLargeIcon(modelLargeBitmap)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)
            .setShowWhen(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
            val pillText = if (mainBattery in 1..100) "$mainBattery%" else if (isDe) "Verb." else "Pods"
            builder.setShortCriticalText(pillText)
        }

        val notification = builder.setTimeoutAfter(CONNECTED_AUTO_DISMISS_MS).build()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA || !notification.hasPromotableCharacteristics()) return false
        notificationManager.notify(CONNECTED_NOTIFICATION_ID, notification)
        activeConnectedMac = mac

        if (!refreshOnly) {
            dismissConnectedRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { cancelConnected() }
            dismissConnectedRunnable = r
            mainHandler.postDelayed(r, CONNECTED_AUTO_DISMISS_MS)
        }
        return true
    }

    fun cancelConnected() {
        dismissConnectedRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissConnectedRunnable = null
        activeConnectedMac = null
        runCatching { notificationManager.cancel(CONNECTED_NOTIFICATION_ID) }
    }

    /**
     * Posts or updates the Non-Root Workout Live Update styled after ColorOS 17 Workout Fluid Cloud.
     */
    fun showWorkout(
        state: WorkoutState,
        liveFallbackBpm: Int?,
        pauseAction: PendingIntent,
        endAction: PendingIntent
    ) {
        ensureWorkoutChannel()

        val bpm = state.latestBpm ?: liveFallbackBpm
        val elapsed = formatDuration(state.measuredSeconds)
        val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)

        val openActivityIntent = if (ColorOsIntegrationPrefs.isEnabled(context)) {
            Intent(context, ColorOsFeatureActivity::class.java).apply {
                putExtra(ColorOsFeatureActivity.EXTRA_FEATURE, ColorOsFeatureActivity.FEATURE_HEART_RATE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        } else {
            context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
        }
        val openPending = PendingIntent.getActivity(
            context,
            20,
            openActivityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when {
            bpm != null -> "$bpm BPM"
            state.paused -> if (isDe) "Workout pausiert" else "Workout paused"
            else -> "-- BPM"
        }

        val minStr = state.minBpm?.toString() ?: "--"
        val avgStr = state.averageBpm?.toString() ?: "--"
        val maxStr = state.maxBpm?.toString() ?: "--"
        val statsLine = if (state.paused) {
            if (isDe) "Pausiert · $elapsed · Ø $avgStr BPM" else "Paused · $elapsed · Avg $avgStr BPM"
        } else {
            "Min $minStr · Avg $avgStr · Max $maxStr BPM"
        }

        val builder = Notification.Builder(context, WORKOUT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_workout_heart)
            .setColor(HEART_RED)
            .setContentTitle(title)
            .setContentText(statsLine)
            .setSubText("AirPods Heart Rate")
            .setLargeIcon(renderRedHeartBitmap())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_WORKOUT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openPending)

        if (!state.paused) {
            val startBaseMs = System.currentTimeMillis() - state.measuredSeconds * 1000L
            builder.setShowWhen(true)
            builder.setUsesChronometer(true)
            builder.setWhen(startBaseMs)
        } else {
            builder.setShowWhen(false)
            builder.setUsesChronometer(false)
        }

        val pauseLabel = when {
            state.paused -> if (isDe) "Fortsetzen" else "Resume"
            else -> if (isDe) "Pause" else "Pause"
        }
        val endLabel = if (isDe) "Beenden" else "End"

        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(
                    context,
                    if (state.paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
                ),
                pauseLabel,
                pauseAction
            ).build()
        )
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                endLabel,
                endAction
            ).build()
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
            val pillText = when {
                state.paused -> if (isDe) "Pause" else "Paused"
                bpm != null -> "$bpm BPM"
                else -> "-- BPM"
            }
            builder.setShortCriticalText(pillText)
            builder.setStyle(buildWorkoutProgressStyle(state, bpm))
        }

        val notification = builder.build()
        runCatching {
            notificationManager.notify(WORKOUT_NOTIFICATION_ID, notification)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                Log.d(
                    TAG,
                    "Workout Live Update posted ($title): canPromote=${notificationManager.canPostPromotedNotifications()} promotable=${notification.hasPromotableCharacteristics()}"
                )
            }
        }.onFailure {
            Log.w(TAG, "Failed to post Workout Live Update", it)
        }
    }

    fun cancelWorkout() {
        runCatching { notificationManager.cancel(WORKOUT_NOTIFICATION_ID) }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildConnectedProgressStyle(batteryPercent: Int, ringColor: Int): Notification.ProgressStyle {
        val style = Notification.ProgressStyle()
        style.setStyledByProgress(false)
        style.setProgressIndeterminate(false)
        val pct = batteryPercent.coerceIn(0, 100)
        style.setProgress(pct)
        style.setProgressSegments(
            listOf(Notification.ProgressStyle.Segment(100).setColor(ringColor))
        )
        return style
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildWorkoutProgressStyle(state: WorkoutState, liveBpm: Int?): Notification.ProgressStyle {
        val style = Notification.ProgressStyle()
        style.setStyledByProgress(false)
        style.setProgressIndeterminate(false)
        style.setProgressTrackerIcon(Icon.createWithResource(context, R.drawable.ic_workout_heart))

        val filled = HeartRateZone.entries.filter { state.zoneCount(it) > 0 }
        var remaining = 100
        val segments = filled.mapIndexedNotNull { index, zone ->
            val length = if (index == filled.lastIndex) {
                remaining
            } else {
                ((state.zoneCount(zone) * 100) / state.measuredSeconds.coerceAtLeast(1))
                    .coerceAtMost(remaining)
            }
            remaining -= length
            if (length <= 0) null
            else Notification.ProgressStyle.Segment(length).setColor(zone.argb)
        }
        if (segments.isNotEmpty()) {
            style.setProgressSegments(segments)
        } else {
            style.setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(HEART_RED)))
        }

        liveBpm?.let { bpm ->
            style.setProgress(((bpm.coerceIn(30, 200) - 30) * 100) / 170)
        }
        return style
    }

    /**
     * Finds the tight non-transparent bounding box of a decoded PNG so model artwork fills the
     * Fluid Cloud pill and expanded card icon cleanly without tiny whitespace margins.
     */
    private fun findOpaqueBounds(src: Bitmap): Rect {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                val alpha = (pixels[rowOffset + x] ushr 24) and 0xFF
                if (alpha > 16) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) {
            Rect(minX, minY, maxX + 1, maxY + 1)
        } else {
            Rect(0, 0, w, h)
        }
    }

    /**
     * Renders the exact model-specific LibrePods buds artwork (e.g. AirPods Pro 3 / Pro 2 / 4 / Max)
     * as a full-detail bitmap for the expanded Fluid Cloud card (`largeIcon`).
     */
    private fun renderModelLargeIconBitmap(@DrawableRes resId: Int): Bitmap {
        val size = 144
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val decoded = runCatching { BitmapFactory.decodeResource(context.resources, resId) }.getOrNull()
        if (decoded != null) {
            val srcRect = findOpaqueBounds(decoded)
            val pad = 10f
            val avail = size - pad * 2f
            val scale = minOf(avail / srcRect.width().coerceAtLeast(1), avail / srcRect.height().coerceAtLeast(1))
            val dstW = srcRect.width() * scale
            val dstH = srcRect.height() * scale
            val left = (size - dstW) / 2f
            val top = (size - dstH) / 2f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(decoded, srcRect, RectF(left, top, left + dstW, top + dstH), paint)
            decoded.recycle()
            return bmp
        }
        val drawable = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_airpods_pill)
        if (drawable != null) {
            val pad = 14
            drawable.setBounds(pad, pad, size - pad, size - pad)
            drawable.draw(canvas)
        }
        return bmp
    }

    /**
     * Renders a crisp monochrome white silhouette of the exact connected AirPods model
     * (`spec.primaryImageRes`) for the status bar / compact Fluid Cloud pill (`smallIcon`).
     */
    private fun renderModelSmallIcon(@DrawableRes resId: Int): Icon? {
        val decoded = runCatching { BitmapFactory.decodeResource(context.resources, resId) }.getOrNull()
            ?: return null
        return try {
            val size = 72
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val srcRect = findOpaqueBounds(decoded)
            val pad = 6f
            val avail = size - pad * 2f
            val scale = minOf(avail / srcRect.width().coerceAtLeast(1), avail / srcRect.height().coerceAtLeast(1))
            val dstW = srcRect.width() * scale
            val dstH = srcRect.height() * scale
            val left = (size - dstW) / 2f
            val top = (size - dstH) / 2f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            canvas.drawBitmap(decoded, srcRect, RectF(left, top, left + dstW, top + dstH), paint)
            Icon.createWithBitmap(out)
        } catch (_: Throwable) {
            null
        } finally {
            decoded.recycle()
        }
    }

    /**
     * Renders the vivid red heart icon matching ColorOS 17's Workout Fluid Cloud card.
     */
    private fun renderRedHeartBitmap(): Bitmap {
        val size = 144
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = HEART_RED
        }
        val w = size.toFloat()
        val h = size.toFloat()
        val path = Path().apply {
            moveTo(w * 0.50f, h * 0.84f)
            cubicTo(w * 0.44f, h * 0.78f, w * 0.14f, h * 0.56f, w * 0.14f, h * 0.36f)
            cubicTo(w * 0.14f, h * 0.21f, w * 0.26f, h * 0.13f, w * 0.37f, h * 0.13f)
            cubicTo(w * 0.44f, h * 0.13f, w * 0.48f, h * 0.17f, w * 0.50f, h * 0.22f)
            cubicTo(w * 0.52f, h * 0.17f, w * 0.56f, h * 0.13f, w * 0.63f, h * 0.13f)
            cubicTo(w * 0.74f, h * 0.13f, w * 0.86f, h * 0.21f, w * 0.86f, h * 0.36f)
            cubicTo(w * 0.86f, h * 0.56f, w * 0.56f, h * 0.78f, w * 0.50f, h * 0.84f)
            close()
        }
        canvas.drawPath(path, paint)
        return bmp
    }

    private fun formatDuration(totalSeconds: Int): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
