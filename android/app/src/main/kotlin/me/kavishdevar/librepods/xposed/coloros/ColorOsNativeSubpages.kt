// GPL-3.0 – 100% native ColorOS 17 COUI in-place PreferenceScreen subpages.
package me.kavishdevar.librepods.xposed.coloros

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale
import kotlin.math.roundToInt

internal object ColorOsNativeSubpages {
    private const val KEY_CHIME_SLIDER = "lp_sp_chime_slider"
    private const val KEY_EQ_CURVE = "lp_sp_eq_curve"
    private const val KEY_HR_CHART = "lp_sp_hr_chart_view"
    private const val KEY_WORKOUT_ZONES = "lp_sp_workout_zones_view"
    private const val KEY_HEAD_3D = "lp_sp_head_3d_view"
    private const val KEY_RECORDER_CTRL = "lp_sp_rec_ctrl_view"
    private const val KEY_FINDMY_MAP = "lp_sp_findmy_map_view"
    private const val KEY_FINDMY_NEARBY_RADAR = "lp_sp_findmy_nearby_radar"
    private const val TAG_SLIDER_BOX = "lp_tone_vol_slider_box"
    private const val TAG_SLIDER_VAL = "lp_tone_vol_slider_val"
    private const val TAG_CUSTOM_WIDGET = "lp_custom_coui_widget"
    private const val TAG_NEARBY_SPEAKER = "lp_nearby_speaker_btn"
    // AirPods AACP CHIME_VOLUME raw byte: 20 = 25%, 80 = 100% (default), 100 = 125% (max).
    private const val CHIME_RAW_MIN = 20
    private const val CHIME_RAW_MAX = 100
    private const val CHIME_RAW_DEFAULT = 80

    private fun rawToPercent(raw: Int): Int =
        (raw.coerceIn(CHIME_RAW_MIN, CHIME_RAW_MAX) * 1.25f).roundToInt()

    private data class PillSliderConfig(
        var value: Int,
        val min: Int,
        val max: Int,
        val snap: Int,
        val ticks: IntArray,
        val minLabel: String,
        val maxLabel: String,
        val formatValue: (Int) -> String,
        var enabled: Boolean,
        var onCommit: (Int) -> Unit
    )

    private val sliderConfigs = mutableMapOf<String, PillSliderConfig>()
    private val boundSliders = mutableMapOf<String, Pair<ColorOsPillSliderView, TextView>>()
    private var eqCurveViewRef: java.lang.ref.WeakReference<ColorOsEqCurveView>? = null
    private var hrChartViewRef: java.lang.ref.WeakReference<ColorOsHrChartView>? = null
    private var workoutZonesViewRef: java.lang.ref.WeakReference<ColorOsWorkoutZonesView>? = null
    private var head3dViewRef: java.lang.ref.WeakReference<ColorOsHead3dView>? = null
    private var recorderViewRef: java.lang.ref.WeakReference<ColorOsRecorderView>? = null
    private var findMyMapViewRef: java.lang.ref.WeakReference<ColorOsFindMyMapView>? = null
    private var nearbyRadarViewRef: java.lang.ref.WeakReference<ColorOsNearbyRadarView>? = null
    private var nearbySelectedKey: String = "case"
    private val nearbyTargetPrefRefs = mutableMapOf<String, java.lang.ref.WeakReference<Any>>()
    private val nearbySpeakerBtnRefs = mutableMapOf<String, java.lang.ref.WeakReference<ColorOsSpeakerActionView>>()
    private var nearbySoundControlCallback: ((Int) -> Unit)? = null
    private var lastNearbySoundNotice: String? = null
    private var nearbyDebugPrefRef: java.lang.ref.WeakReference<Any>? = null
    private var nearbyStatusPrefRef: java.lang.ref.WeakReference<Any>? = null
    private var nearbyShowDebug: Boolean = true
    private var lastNearbyJson: org.json.JSONObject? = null
    private var findMySyncNowPrefRef: java.lang.ref.WeakReference<Any>? = null
    private var findMyAutoPrefRef: java.lang.ref.WeakReference<Any>? = null
    private var findMyLeftBehindPrefRef: java.lang.ref.WeakReference<Any>? = null
    private var lbSwitchPrefRef: java.lang.ref.WeakReference<Any>? = null
    private var lbZonesCatRef: java.lang.ref.WeakReference<Any>? = null
    private var lbZonesRefreshFn: ((String) -> Unit)? = null
    private var lbLastZonesJson: String? = null
    private val findMyDevPrefRefs = mutableMapOf<Int, java.lang.ref.WeakReference<Any>>()
    private var findMySyncRequestedAt: Long = 0L
    private var findMyInfoBeforeSync: String? = null
    private var lastLiveAutoInfo: String = ""
    @Volatile var lastFindMySignedIn: Boolean = false
    @Volatile private var forcedSignedOutUntilMs: Long = 0L

    fun effectiveFindMySignedIn(live: ColorOsPodsState?): Boolean =
        (live?.findMySignedIn == true) && System.currentTimeMillis() > forcedSignedOutUntilMs
    private val cyclePrefRefs = mutableMapOf<Int, java.lang.ref.WeakReference<Any>>()
    private var localCycleMask: Int = 0x0E
    private var findMyPinLat = 51.163375
    private var findMyPinLon = 10.447683
    private var findMyHasPin = false
    private var moduleApkPath: String? = null
    private var eqBandValues = intArrayOf(50, 50, 50)
    private var eqCurveCommit: ((low: Int, mid: Int, high: Int) -> Unit)? = null
    private var eqCurveEnabled: Boolean = true
    private val hrHistory = ArrayList<Int>()
    private var workoutRunning = false
    private var recorderActive = false
    private var recorderL2capConnected = false
    private var recorderToggleCallback: ((Boolean) -> Unit)? = null
    private var onRecordingListUpdated: ((String) -> Unit)? = null
    private var onRecordingLongPress: ((View, Int, String) -> Unit)? = null
    private var recordingNamesByIdx = mutableMapOf<Int, String>()
    private var gestureTestPrefRef: java.lang.ref.WeakReference<Any>? = null
    private var liveReceiver: android.content.BroadcastReceiver? = null
    private var liveReceiverCtx: java.lang.ref.WeakReference<Context>? = null
    private var sliderHookInstalled = false

    fun registerAdaptiveSlider(
        initialValue: Int,
        enabled: Boolean,
        onCommit: (Int) -> Unit
    ) {
        sliderConfigs["lp_pref_adaptive_strength"] = PillSliderConfig(
            value = initialValue.coerceIn(0, 100),
            min = 0,
            max = 100,
            snap = 50,
            ticks = intArrayOf(0, 25, 50, 75, 100),
            minLabel = loc("Less Noise", "Weniger Geräusche"),
            maxLabel = loc("More Noise", "Mehr Geräusche"),
            formatValue = { "$it%" },
            enabled = enabled,
            onCommit = onCommit
        )
    }

    fun onSubpageClosed(ctx: Context, mac: String) {
        liveReceiver?.let { r ->
            runCatching { liveReceiverCtx?.get()?.unregisterReceiver(r) }
        }
        liveReceiver = null
        liveReceiverCtx = null
        gestureTestPrefRef = null
        findMySyncNowPrefRef = null
        findMyAutoPrefRef = null
        findMyLeftBehindPrefRef = null
        lbSwitchPrefRef = null
        lbZonesCatRef = null
        lbZonesRefreshFn = null
        lbLastZonesJson = null
        findMyDevPrefRefs.clear()
        findMySyncRequestedAt = 0L
        findMyInfoBeforeSync = null
        cyclePrefRefs.clear()
        nearbyRadarViewRef?.get()?.stopPulse()
        nearbyRadarViewRef = null
        nearbyTargetPrefRefs.clear()
        nearbySpeakerBtnRefs.clear()
        nearbySoundControlCallback = null
        lastNearbySoundNotice = null
        nearbyDebugPrefRef = null
        nearbyStatusPrefRef = null
        lastNearbyJson = null
        onRecordingListUpdated = null
        onRecordingLongPress = null
        // Stop head tracking & nearby BLE scan streams if active
        runCatching {
            ctx.sendColorOsControl(
                android.content.Intent(ACTION_COLOROS_CONTROL)
                    .setPackage("me.kavishdevar.librepods")
                    .putExtra("mac", mac)
                    .putExtra("kind", "head_tracking")
                    .putExtra("value", 0)
            )
            ctx.sendColorOsControl(
                android.content.Intent(ACTION_COLOROS_CONTROL)
                    .setPackage("me.kavishdevar.librepods")
                    .putExtra("mac", mac)
                    .putExtra("kind", "nearby_stop")
                    .putExtra("value", 0)
            )
        }
    }

    private fun registerLiveSubpageReceiver(ctx: Context) {
        liveReceiver?.let { r ->
            runCatching { liveReceiverCtx?.get()?.unregisterReceiver(r) }
        }
        val appCtx = ctx.applicationContext ?: ctx
        val recv = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    "me.kavishdevar.librepods.COLOROS_HEAD_POSE" -> {
                        val x = intent.getFloatExtra("x", 0f)
                        val y = intent.getFloatExtra("y", 0f)
                        val z = intent.getFloatExtra("z", 0f)
                        head3dViewRef?.get()?.setPose(x, y, z)
                    }
                    "me.kavishdevar.librepods.COLOROS_GESTURE_RESULT" -> {
                        val yes = intent.getBooleanExtra("yes", true)
                        val msg = if (yes) loc("\"Yes\" (Nod) detected!", "„Ja“ (Nicken) erkannt!")
                        else loc("\"No\" (Shake) detected!", "„Nein“ (Kopfschütteln) erkannt!")
                        gestureTestPrefRef?.get()?.let { setSummary(it, msg) }
                    }
                    "me.kavishdevar.librepods.COLOROS_RECORDINGS_UPDATED" -> {
                        val listStr = intent.getStringExtra("list") ?: ""
                        onRecordingListUpdated?.invoke(listStr)
                    }
                    "me.kavishdevar.librepods.COLOROS_FINDMY_UPDATED" -> {
                        val status = intent.getStringExtra("status").orEmpty()
                        if (intent.getBooleanExtra("account_changed", false)) {
                            val nowSignedIn = intent.getBooleanExtra("signed_in", false)
                            if (nowSignedIn) {
                                forcedSignedOutUntilMs = 0L
                            } else {
                                forcedSignedOutUntilMs = System.currentTimeMillis() + 5_000L
                            }
                        }
                        findMySyncRequestedAt = 0L
                        findMySyncNowPrefRef?.get()?.let { pref ->
                            setSummary(
                                pref,
                                status.ifBlank { "Location synchronized." }
                            )
                        }
                    }
                    "me.kavishdevar.librepods.COLOROS_NEARBY_STATE" -> {
                        val raw = intent.getStringExtra("json") ?: return
                        runCatching {
                            val obj = org.json.JSONObject(raw)
                            lastNearbyJson = obj
                            updateNearbyUi(obj)
                        }
                    }
                }
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction("me.kavishdevar.librepods.COLOROS_HEAD_POSE")
            addAction("me.kavishdevar.librepods.COLOROS_GESTURE_RESULT")
            addAction("me.kavishdevar.librepods.COLOROS_RECORDINGS_UPDATED")
            addAction("me.kavishdevar.librepods.COLOROS_FINDMY_UPDATED")
            addAction("me.kavishdevar.librepods.COLOROS_NEARBY_STATE")
        }
        runCatching {
            appCtx.registerReceiver(recv, filter, Context.RECEIVER_EXPORTED)
            liveReceiver = recv
            liveReceiverCtx = java.lang.ref.WeakReference(appCtx)
        }
    }

    fun updateSliderValue(key: String, newValue: Int) {
        val cfg = sliderConfigs[key] ?: return
        val clamped = newValue.coerceIn(cfg.min, cfg.max)
        if (cfg.value == clamped) return
        cfg.value = clamped
        boundSliders[key]?.let { (sv, tv) ->
            sv.setProgressValue(clamped)
            tv.text = cfg.formatValue(clamped)
        }
    }

    fun onLiveStateUpdated(state: ColorOsPodsState?) {
        if (state == null) return
        updateSliderValue("lp_pref_adaptive_strength", state.adaptiveStrength)
        updateSliderValue(KEY_CHIME_SLIDER, state.chimeVolume)
        updateSliderValue("lp_sp_tr_amp", state.trAmp)
        updateSliderValue("lp_sp_tr_bal", state.trBal)
        updateSliderValue("lp_sp_tr_tone", state.trTone)
        updateSliderValue("lp_sp_tr_anr", state.trAnr)
        if (eqBandValues[0] != state.eqLow || eqBandValues[1] != state.eqMid || eqBandValues[2] != state.eqHigh) {
            eqBandValues = intArrayOf(state.eqLow, state.eqMid, state.eqHigh)
            eqCurveViewRef?.get()?.setBands(state.eqLow, state.eqMid, state.eqHigh)
        }
        if (state.heartRateBpm > 0) {
            if (hrHistory.size >= 60) hrHistory.removeAt(0)
            hrHistory.add(state.heartRateBpm)
            hrChartViewRef?.get()?.updateSamples(hrHistory.toList(), state.heartRateBpm)
            workoutZonesViewRef?.get()?.updateSamples(hrHistory.toList(), workoutRunning)
        }
        recorderActive = state.isRecording
        recorderL2capConnected = state.isConnected
        recorderViewRef?.get()?.let {
            it.setL2capConnected(state.isConnected)
            it.setRecording(state.isRecording)
        }
        if (cyclePrefRefs.isNotEmpty() && state.cycleMask != localCycleMask) {
            localCycleMask = state.cycleMask
            for ((bit, ref) in cyclePrefRefs) {
                ref.get()?.let { setChecked(it, (state.cycleMask and bit) != 0) }
            }
        }
        updateFindMyLiveUi(state)
    }

    private fun updateFindMyLiveUi(state: ColorOsPodsState) {
        lastLiveAutoInfo = state.findMyAutoInfo
        findMyLeftBehindPrefRef?.get()?.let { pref ->
            val zoneCount = runCatching { org.json.JSONArray(state.leftBehindSafeZonesJson).length() }.getOrDefault(0)
            val statusTxt = state.leftBehindStatus.ifBlank { if (state.leftBehindEnabled) "On" else "Off" }
            val summary = if (state.leftBehindEnabled && zoneCount > 0) {
                "$statusTxt • $zoneCount Safe ${if (zoneCount == 1) "Zone" else "Zones"}"
            } else {
                statusTxt
            }
            setSummary(pref, summary)
        }
        lbSwitchPrefRef?.get()?.let { pref ->
            setSummary(
                pref,
                state.leftBehindStatus.takeIf { it.isNotBlank() && state.leftBehindEnabled }
                    ?: "Alert when you leave your Charging Case or AirPods behind."
            )
        }
        if (lbZonesRefreshFn != null && state.leftBehindSafeZonesJson != lbLastZonesJson) {
            lbLastZonesJson = state.leftBehindSafeZonesJson
            lbZonesRefreshFn?.invoke(state.leftBehindSafeZonesJson)
        }
        if (findMyAutoPrefRef?.get() == null && findMyMapViewRef?.get() == null && findMySyncNowPrefRef?.get() == null) return
        if (findMySyncRequestedAt > 0L) {
            val infoChanged = state.findMyAutoInfo.isNotBlank() && state.findMyAutoInfo != findMyInfoBeforeSync
            val timedOut = System.currentTimeMillis() - findMySyncRequestedAt > 25_000L
            if (infoChanged || timedOut) {
                findMySyncRequestedAt = 0L
                findMySyncNowPrefRef?.get()?.let { pref ->
                    setSummary(
                        pref,
                        state.findMyAutoInfo.takeIf { it.isNotBlank() }
                            ?: loc("Location synchronized.", "Standort synchronisiert.")
                    )
                }
            }
        }
        findMyAutoPrefRef?.get()?.let { pref ->
            val info = state.findMyAutoInfo.takeIf { it.isNotBlank() }
            setSummary(
                pref,
                info?.let { loc("Updates every 15 min • $it", "Aktualisiert alle 15 Min. • $it") }
                    ?: loc("Updates every 15 minutes in background.", "Aktualisiert alle 15 Minuten im Hintergrund.")
            )
        }
        if (state.findMyItemsJson.isNotBlank()) {
            runCatching {
                val arr = org.json.JSONArray(state.findMyItemsJson)
                data class FmEntry(val label: String, val lat: Double?, val lon: Double?, val ts: Long, val src: String)
                val parsed = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    FmEntry(
                        o.optString("label"),
                        if (o.has("lat")) o.optDouble("lat") else null,
                        if (o.has("lon")) o.optDouble("lon") else null,
                        o.optLong("ts", 0L),
                        o.optString("src", "iCloud")
                    )
                }
                fun findEntry(vararg needles: String) = parsed.firstOrNull { e ->
                    val low = e.label.lowercase(Locale.ROOT)
                    needles.any { low.contains(it) }
                }
                val entries = listOf(
                    findEntry("case", "ladecase", "etui") ?: parsed.getOrNull(0),
                    findEntry("left", "links", "linker") ?: parsed.getOrNull(1),
                    findEntry("right", "rechts", "rechter") ?: parsed.getOrNull(2)
                )
                val firstWithCoords = entries.firstOrNull { it?.lat != null && it.lon != null }
                if (firstWithCoords?.lat != null && firstWithCoords.lon != null) {
                    findMyPinLat = firstWithCoords.lat
                    findMyPinLon = firstWithCoords.lon
                    findMyHasPin = true
                    findMyMapViewRef?.get()?.setLocation(firstWithCoords.lat, firstWithCoords.lon, true)
                }
                entries.forEachIndexed { idx, entry ->
                    val pref = findMyDevPrefRefs[idx]?.get() ?: return@forEachIndexed
                    val summary = if (entry?.lat != null && entry.lon != null) {
                        val ageMin = ((System.currentTimeMillis() - entry.ts) / 60_000L).coerceAtLeast(0L)
                        val ageTxt = when {
                            ageMin < 1L -> loc("Just now", "Gerade eben")
                            ageMin < 60L -> loc("${ageMin}m ago", "vor ${ageMin} Min.")
                            else -> loc("${ageMin / 60}h ago", "vor ${ageMin / 60} Std.")
                        }
                        val srcTag = if (entry.src.isNotBlank()) " · ${entry.src}" else ""
                        "$ageTxt$srcTag • ${String.format(Locale.US, "%.4f, %.4f", entry.lat, entry.lon)}"
                    } else {
                        loc("No location available yet", "Noch kein Standort verfügbar")
                    }
                    setSummary(pref, summary)
                }
            }
        }
    }
    private var hostClassLoader: ClassLoader? = null

    fun installSliderHook(host: ColorOsHost) {
        hostClassLoader = host.loader
        moduleApkPath = runCatching { host.module.moduleApplicationInfo.sourceDir }.getOrNull()
        if (sliderHookInstalled) return
        sliderHookInstalled = true
        runCatching {
            val couiPrefCls = host.loader.loadClass("com.coui.appcompat.preference.COUIPreference")
            val bindMethod = couiPrefCls.declaredMethods.firstOrNull {
                it.name == "Z" && it.returnType == Void.TYPE && it.parameterCount == 1
            } ?: couiPrefCls.declaredMethods.firstOrNull {
                it.name == "onBindViewHolder" && it.parameterCount == 1
            } ?: return@runCatching
            host.module.hook(bindMethod).intercept { chain ->
                val res = chain.proceed()
                val pref = chain.thisObject ?: return@intercept res
                val holder = chain.args.firstOrNull() ?: return@intercept res
                runCatching { bindChimeSliderIfNeeded(pref, holder) }
                res
            }
        }.onFailure { Log.w(TAG, "COUI slider bind hook unavailable", it) }
    }

    private fun extractItemView(pref: Any, holder: Any): View? {
        var cur: Class<*>? = holder.javaClass
        while (cur != null) {
            runCatching {
                val f = cur.getDeclaredField("itemView").apply { isAccessible = true }
                (f.get(holder) as? View)?.let { return it }
            }
            cur = cur.superclass
        }
        return runCatching {
            pref.javaClass.getDeclaredField("Y").apply { isAccessible = true }.get(pref) as? View
        }.getOrNull()
    }

    private fun getKey(pref: Any): String? {
        val m = findMethod(pref.javaClass, "getKey") ?: findMethod(pref.javaClass, "w")
        return runCatching { m?.invoke(pref) as? String }.getOrNull()
    }

    private fun isEnabled(pref: Any): Boolean {
        val m = findMethod(pref.javaClass, "isEnabled") ?: findMethod(pref.javaClass, "P")
        return runCatching { m?.invoke(pref) as? Boolean }.getOrNull() ?: true
    }

    private fun bindChimeSliderIfNeeded(pref: Any, holder: Any) {
        val itemView = extractItemView(pref, holder) as? ViewGroup ?: return
        val key = getKey(pref)
        val existingBox = itemView.findViewWithTag<View>(TAG_SLIDER_BOX)
        val existingVal = itemView.findViewWithTag<View>(TAG_SLIDER_VAL)
        val existingCustom = itemView.findViewWithTag<View>(TAG_CUSTOM_WIDGET)
        val widgetFrame = itemView.findViewById<View>(android.R.id.widget_frame)

        // Keep the COUI card background at full opacity and dim ONLY child content when disabled
        // so disabled rows stay grayed out instead of turning black.
        itemView.alpha = 1f
        val contentAlpha = if (key != null && key.startsWith("lp_") && !isEnabled(pref)) 0.38f else 1f
        for (i in 0 until itemView.childCount) {
            itemView.getChildAt(i).alpha = contentAlpha
        }

        // Long-press on saved recording rows opens Rename / Share / Delete menu
        if (key != null && key.startsWith("lp_sp_rec_item_")) {
            val idx = key.removePrefix("lp_sp_rec_item_").toIntOrNull()
            if (idx != null) {
                itemView.isLongClickable = true
                itemView.setOnLongClickListener {
                    val name = recordingNamesByIdx[idx] ?: "Recording"
                    onRecordingLongPress?.invoke(itemView, idx, name)
                    true
                }
            }
        } else {
            itemView.setOnLongClickListener(null)
        }

        if (key == KEY_EQ_CURVE || key == KEY_HR_CHART || key == KEY_WORKOUT_ZONES || key == KEY_HEAD_3D || key == KEY_RECORDER_CTRL || key == KEY_FINDMY_MAP || key == KEY_FINDMY_NEARBY_RADAR) {
            (existingBox?.parent as? ViewGroup)?.removeView(existingBox)
            (existingVal?.parent as? ViewGroup)?.removeView(existingVal)
            widgetFrame?.visibility = View.GONE
            val titleTv = itemView.findViewById<TextView>(android.R.id.title) ?: return
            val titleParent = titleTv.parent as? ViewGroup ?: return
            val ctx = itemView.context
            val d = ctx.resources.displayMetrics.density

            fun attachWidget(heightDp: Float, factory: () -> View): View {
                (existingCustom?.parent as? ViewGroup)?.removeView(existingCustom)
                val v = factory().apply {
                    tag = TAG_CUSTOM_WIDGET
                    layoutParams = if (titleParent is RelativeLayout) {
                        RelativeLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (heightDp * d).roundToInt()
                        ).apply {
                            addRule(RelativeLayout.BELOW, android.R.id.title)
                            topMargin = (10f * d).roundToInt()
                            bottomMargin = (6f * d).roundToInt()
                        }
                    } else {
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (heightDp * d).roundToInt()
                        ).apply {
                            topMargin = (10f * d).roundToInt()
                            bottomMargin = (6f * d).roundToInt()
                        }
                    }
                }
                titleParent.addView(v)
                return v
            }

            when (key) {
                KEY_EQ_CURVE -> {
                    val curve = (existingCustom as? ColorOsEqCurveView)
                        ?: attachWidget(200f) { ColorOsEqCurveView(ctx) } as ColorOsEqCurveView
                    curve.curveEnabled = eqCurveEnabled
                    curve.onBandsCommitted = { l, m, h ->
                        eqBandValues = intArrayOf(l, m, h)
                        eqCurveCommit?.invoke(l, m, h)
                    }
                    curve.setBands(eqBandValues[0], eqBandValues[1], eqBandValues[2])
                    eqCurveViewRef = java.lang.ref.WeakReference(curve)
                }
                KEY_HR_CHART -> {
                    val chart = (existingCustom as? ColorOsHrChartView)
                        ?: attachWidget(190f) { ColorOsHrChartView(ctx) } as ColorOsHrChartView
                    chart.updateSamples(hrHistory.toList(), hrHistory.lastOrNull() ?: 0)
                    hrChartViewRef = java.lang.ref.WeakReference(chart)
                }
                KEY_WORKOUT_ZONES -> {
                    val zones = (existingCustom as? ColorOsWorkoutZonesView)
                        ?: attachWidget(195f) { ColorOsWorkoutZonesView(ctx) } as ColorOsWorkoutZonesView
                    zones.updateSamples(hrHistory.toList(), workoutRunning)
                    workoutZonesViewRef = java.lang.ref.WeakReference(zones)
                }
                KEY_HEAD_3D -> {
                    val head = (existingCustom as? ColorOsHead3dView)
                        ?: attachWidget(210f) { ColorOsHead3dView(ctx) } as ColorOsHead3dView
                    head3dViewRef = java.lang.ref.WeakReference(head)
                }
                KEY_RECORDER_CTRL -> {
                    val rec = (existingCustom as? ColorOsRecorderView)
                        ?: attachWidget(140f) { ColorOsRecorderView(ctx) } as ColorOsRecorderView
                    rec.setL2capConnected(recorderL2capConnected)
                    rec.setRecording(recorderActive)
                    rec.onToggle = { want -> recorderToggleCallback?.invoke(want) }
                    recorderViewRef = java.lang.ref.WeakReference(rec)
                }
                KEY_FINDMY_MAP -> {
                    val map = (existingCustom as? ColorOsFindMyMapView)
                        ?: attachWidget(240f) { ColorOsFindMyMapView(ctx) } as ColorOsFindMyMapView
                    map.setLocation(findMyPinLat, findMyPinLon, findMyHasPin)
                    findMyMapViewRef = java.lang.ref.WeakReference(map)
                }
                KEY_FINDMY_NEARBY_RADAR -> {
                    val radar = (existingCustom as? ColorOsNearbyRadarView)
                        ?: attachWidget(270f) { ColorOsNearbyRadarView(ctx) } as ColorOsNearbyRadarView
                    nearbyRadarViewRef = java.lang.ref.WeakReference(radar)
                    lastNearbyJson?.let { updateNearbyUi(it) }
                }
            }
            return
        } else {
            (existingCustom?.parent as? ViewGroup)?.removeView(existingCustom)
        }

        val existingSpeaker = itemView.findViewWithTag<View>(TAG_NEARBY_SPEAKER)
        val nearbyKeyId = when (key) {
            "lp_sp_nb_dev_case" -> "case"
            "lp_sp_nb_dev_left" -> "left"
            "lp_sp_nb_dev_right" -> "right"
            else -> null
        }
        if (nearbyKeyId != null) {
            (existingCustom?.parent as? ViewGroup)?.removeView(existingCustom)
            (existingBox?.parent as? ViewGroup)?.removeView(existingBox)
            (existingVal?.parent as? ViewGroup)?.removeView(existingVal)
            val ctx = itemView.context
            val d = ctx.resources.displayMetrics.density
            val sizePx = (40f * d).roundToInt()
            val targetCode = when (nearbyKeyId) {
                "case" -> 0
                "left" -> 1
                else -> 2
            }
            val btn = (existingSpeaker as? ColorOsSpeakerActionView) ?: ColorOsSpeakerActionView(ctx).apply {
                tag = TAG_NEARBY_SPEAKER
                isClickable = true
                isFocusable = true
                val wfGroup = widgetFrame as? ViewGroup
                val host = wfGroup ?: (itemView.findViewById<TextView>(android.R.id.title)?.parent as? ViewGroup)
                if (host != null) {
                    if (host === wfGroup) {
                        host.visibility = View.VISIBLE
                        layoutParams = ViewGroup.MarginLayoutParams(sizePx, sizePx).apply {
                            marginStart = (8f * d).roundToInt()
                        }
                        host.addView(this)
                    } else if (host is RelativeLayout) {
                        layoutParams = RelativeLayout.LayoutParams(sizePx, sizePx).apply {
                            addRule(RelativeLayout.ALIGN_PARENT_END)
                            addRule(RelativeLayout.CENTER_VERTICAL)
                        }
                        host.addView(this)
                    }
                }
            }
            btn.setOnClickListener {
                nearbySoundControlCallback?.invoke(targetCode)
            }
            nearbySpeakerBtnRefs[nearbyKeyId] = java.lang.ref.WeakReference(btn)
            lastNearbyJson?.let { applyNearbySpeakerState(nearbyKeyId, btn, it.optJSONObject("sound")) }
            return
        } else {
            (existingSpeaker?.parent as? ViewGroup)?.removeView(existingSpeaker)
        }

        val state = if (key != null) sliderConfigs[key] else null
        if (state == null) {
            (existingBox?.parent as? ViewGroup)?.removeView(existingBox)
            (existingVal?.parent as? ViewGroup)?.removeView(existingVal)
            return
        }

        val titleTv = itemView.findViewById<TextView>(android.R.id.title) ?: return
        val titleParent = titleTv.parent as? ViewGroup ?: return
        val ctx = itemView.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Float) = (v * d).roundToInt()

        widgetFrame?.visibility = View.GONE

        // Value readout aligned to the top-right of the title row
        val valTv = (existingVal as? TextView) ?: TextView(ctx).apply {
            tag = TAG_SLIDER_VAL
            textSize = 14f
            setTextColor(Color.parseColor("#8E8E93"))
            if (titleParent is RelativeLayout) {
                layoutParams = RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    addRule(RelativeLayout.ALIGN_PARENT_END)
                    addRule(RelativeLayout.ALIGN_BASELINE, android.R.id.title)
                }
            }
            titleParent.addView(this)
        }
        valTv.text = state.formatValue(state.value)
        valTv.alpha = if (state.enabled) 1f else 0.4f

        val box = (existingBox as? LinearLayout) ?: LinearLayout(ctx).apply {
            tag = TAG_SLIDER_BOX
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            if (titleParent is RelativeLayout) {
                layoutParams = RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    addRule(RelativeLayout.BELOW, android.R.id.title)
                    topMargin = dp(10f)
                    bottomMargin = dp(4f)
                }
            } else {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(10f)
                    bottomMargin = dp(4f)
                }
            }

            val slider = ColorOsPillSliderView(ctx, hostClassLoader ?: ctx.classLoader).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(32f)
                )
            }
            addView(slider)

            val labelsRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(2f)
                }
                addView(TextView(ctx).apply {
                    text = state.minLabel
                    textSize = 12f
                    setTextColor(Color.parseColor("#8E8E93"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(TextView(ctx).apply {
                    text = state.maxLabel
                    textSize = 12f
                    gravity = Gravity.END
                    setTextColor(Color.parseColor("#8E8E93"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
            }
            addView(labelsRow)
            titleParent.addView(this)
        }

        val labelsRow = box.getChildAt(1) as? LinearLayout
        (labelsRow?.getChildAt(0) as? TextView)?.text = state.minLabel
        (labelsRow?.getChildAt(1) as? TextView)?.text = state.maxLabel

        val slider = box.getChildAt(0) as? ColorOsPillSliderView ?: return
        slider.minValue = state.min
        slider.maxValue = state.max
        slider.snapValue = state.snap
        slider.tickValues = state.ticks
        slider.sliderEnabled = state.enabled
        slider.setProgressValue(state.value)
        if (key != null) boundSliders[key] = slider to valTv
        slider.onValueChanged = { raw ->
            state.value = raw
            valTv.text = state.formatValue(raw)
        }
        slider.onValueCommitted = { raw ->
            state.value = raw
            valTv.text = state.formatValue(raw)
            state.onCommit(raw)
        }
    }

    /** Interactive native 3-band EQ curve rendered inside a COUI preference card: drag Bass, Mid, or Treble directly. */
    private class ColorOsEqCurveView(context: Context) : View(context) {
        var curveEnabled: Boolean = true
            set(value) {
                field = value
                alpha = if (value) 1f else 0.38f
                invalidate()
            }
        var onBandsCommitted: ((low: Int, mid: Int, high: Int) -> Unit)? = null

        private val bands = intArrayOf(50, 50, 50)
        private var activeBand: Int = -1
        private var lastHapticVal: Int = 50
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#3D9EB0")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3D9EB0") }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(75, 61, 158, 176) }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            color = Color.parseColor("#8E8E93")
        }
        private val valPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            color = Color.parseColor("#3D9EB0")
        }
        private val path = Path()

        fun setBands(l: Int, m: Int, h: Int) {
            bands[0] = l.coerceIn(0, 100)
            bands[1] = m.coerceIn(0, 100)
            bands[2] = h.coerceIn(0, 100)
            invalidate()
        }

        private fun pointXs(w: Float, d: Float): FloatArray {
            val padX = 24f * d
            return floatArrayOf(
                padX + (w - 2 * padX) * 0.14f,
                w * 0.5f,
                w - padX - (w - 2 * padX) * 0.14f
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val padX = 24f * d
            val topY = 26f * d
            val bottomY = h - 28f * d
            val spanY = (bottomY - topY).coerceAtLeast(1f)
            val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

            gridPaint.color = if (dark) Color.argb(40, 255, 255, 255) else Color.argb(35, 0, 0, 0)
            for (frac in floatArrayOf(0f, 0.5f, 1f)) {
                val y = topY + frac * spanY
                canvas.drawLine(padX, y, w - padX, y, gridPaint)
            }

            val xs = pointXs(w, d)
            val ys = FloatArray(3) { i -> bottomY - (bands[i] / 100f) * spanY }

            linePaint.strokeWidth = 3.2f * d
            path.reset()
            path.moveTo(padX, ys[0])
            path.cubicTo((padX + xs[0]) / 2f, ys[0], (padX + xs[0]) / 2f, ys[0], xs[0], ys[0])
            path.cubicTo((xs[0] + xs[1]) / 2f, ys[0], (xs[0] + xs[1]) / 2f, ys[1], xs[1], ys[1])
            path.cubicTo((xs[1] + xs[2]) / 2f, ys[1], (xs[1] + xs[2]) / 2f, ys[2], xs[2], ys[2])
            path.cubicTo((xs[2] + w - padX) / 2f, ys[2], (xs[2] + w - padX) / 2f, ys[2], w - padX, ys[2])
            canvas.drawPath(path, linePaint)

            val names = arrayOf("Bass", "Mid", "Treble")
            labelPaint.textSize = 12f * d
            valPaint.textSize = 11.5f * d
            for (i in 0..2) {
                val px = xs[i]
                val py = ys[i]
                val isAct = activeBand == i
                if (isAct) {
                    canvas.drawCircle(px, py, 16f * d, haloPaint)
                }
                canvas.drawCircle(px, py, (if (isAct) 9.5f else 7.5f) * d, dotRingPaint)
                canvas.drawCircle(px, py, (if (isAct) 5.2f else 4.2f) * d, dotPaint)
                canvas.drawText("${bands[i]}%", px, (py - 12f * d).coerceAtLeast(13f * d), valPaint)
                canvas.drawText(names[i], px, h - 6f * d, labelPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!curveEnabled) return false
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return false
            val topY = 26f * d
            val bottomY = h - 28f * d
            val spanY = (bottomY - topY).coerceAtLeast(1f)
            val xs = pointXs(w, d)

            fun valFromY(y: Float): Int =
                (((bottomY - y) / spanY) * 100f).roundToInt().coerceIn(0, 100)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    activeBand = (0..2).minByOrNull { kotlin.math.abs(event.x - xs[it]) } ?: 1
                    val v = valFromY(event.y)
                    bands[activeBand] = v
                    lastHapticVal = v
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activeBand in 0..2) {
                        val v = valFromY(event.y)
                        if (v != bands[activeBand]) {
                            bands[activeBand] = v
                            if (kotlin.math.abs(v - lastHapticVal) >= 5 || v == 0 || v == 50 || v == 100) {
                                lastHapticVal = v
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            invalidate()
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    val band = activeBand
                    activeBand = -1
                    invalidate()
                    if (band in 0..2) {
                        onBandsCommitted?.invoke(bands[0], bands[1], bands[2])
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    /** Native ColorOS 17 Live Heart Rate BPM + Line Chart embedded directly in a COUI card. */
    private class ColorOsHrChartView(context: Context) : View(context) {
        private var samples: List<Int> = emptyList()
        private var currentBpm: Int = 0
        private val bpmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            color = Color.WHITE
            isFakeBoldText = true
        }
        private val statsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.RIGHT
            color = Color.parseColor("#8E8E93")
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.2f }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#FF3B30")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF3B30") }
        private val innerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val path = Path()
        private val fillPath = Path()

        fun updateSamples(list: List<Int>, bpm: Int) {
            samples = list
            currentBpm = bpm
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

            bpmPaint.color = if (dark) Color.WHITE else Color.parseColor("#111111")
            bpmPaint.textSize = 26f * d
            canvas.drawText(if (currentBpm > 0) "$currentBpm BPM" else "-- BPM", 4f * d, 28f * d, bpmPaint)

            if (samples.isNotEmpty()) {
                val min = samples.min()
                val max = samples.max()
                val avg = samples.average().roundToInt()
                statsPaint.textSize = 12f * d
                canvas.drawText("Min $min • Ø $avg • Max $max", w - 4f * d, 24f * d, statsPaint)
            }

            val topY = 48f * d
            val bottomY = h - 10f * d
            val spanY = (bottomY - topY).coerceAtLeast(1f)
            val leftAxisW = 34f * d
            val chartW = (w - leftAxisW).coerceAtLeast(1f)

            val rawMin = if (samples.isNotEmpty()) samples.min() else 60
            val rawMax = if (samples.isNotEmpty()) samples.max() else 100
            val minBpm = (((rawMin - 5) / 10) * 10).coerceAtLeast(40)
            val maxBpm = ((((rawMax + 14) / 10) * 10)).coerceAtLeast(minBpm + 30)

            // Y-axis labels & grid lines in steps of 10 BPM
            gridPaint.color = if (dark) Color.argb(38, 255, 255, 255) else Color.argb(32, 0, 0, 0)
            statsPaint.textAlign = Paint.Align.LEFT
            statsPaint.textSize = 10.5f * d
            val step = if (maxBpm - minBpm > 60) 20 else 10
            var tick = minBpm
            while (tick <= maxBpm) {
                val norm = (tick - minBpm).toFloat() / (maxBpm - minBpm)
                val y = topY + (1f - norm) * spanY
                canvas.drawLine(leftAxisW, y, w, y, gridPaint)
                canvas.drawText(tick.toString(), 2f * d, y + 3.5f * d, statsPaint)
                tick += step
            }
            statsPaint.textAlign = Paint.Align.RIGHT

            if (samples.size < 2) {
                if (samples.size == 1) {
                    val norm = (samples[0] - minBpm).toFloat() / (maxBpm - minBpm)
                    val y = topY + (1f - norm.coerceIn(0f, 1f)) * spanY
                    canvas.drawCircle(leftAxisW + chartW / 2f, y, 5f * d, dotPaint)
                }
                return
            }

            path.reset()
            fillPath.reset()
            var lastX = leftAxisW
            var lastY = bottomY
            samples.forEachIndexed { idx, bpm ->
                val x = leftAxisW + idx.toFloat() / (samples.size - 1) * chartW
                val norm = (bpm - minBpm).toFloat() / (maxBpm - minBpm)
                val y = topY + (1f - norm.coerceIn(0f, 1f)) * spanY
                if (idx == 0) {
                    path.moveTo(x, y)
                    fillPath.moveTo(x, bottomY)
                    fillPath.lineTo(x, y)
                } else {
                    path.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
                lastX = x
                lastY = y
            }
            fillPath.lineTo(lastX, bottomY)
            fillPath.close()
            fillPaint.shader = android.graphics.LinearGradient(
                0f, topY, 0f, bottomY,
                Color.argb(80, 255, 59, 48),
                Color.TRANSPARENT,
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawPath(fillPath, fillPaint)
            linePaint.strokeWidth = 2.6f * d
            canvas.drawPath(path, linePaint)
            canvas.drawCircle(lastX, lastY, 5f * d, dotPaint)
            canvas.drawCircle(lastX, lastY, 2.4f * d, innerDotPaint)
        }
    }

    /** Native ColorOS 17 Heart Rate Zones bars + workout timer rendered inside a COUI card. */
    private class ColorOsWorkoutZonesView(context: Context) : View(context) {
        private var samples: List<Int> = emptyList()
        private var running = false
        private var elapsedSec = 0
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#9E9E9E") }
        private val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.RIGHT
            color = Color.parseColor("#9E9E9E")
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3D9EB0") }
        private val rect = RectF()
        private val tick = object : Runnable {
            override fun run() {
                if (!running) return
                elapsedSec++
                invalidate()
                postDelayed(this, 1000L)
            }
        }

        fun updateSamples(list: List<Int>, isRunning: Boolean) {
            samples = list
            if (running != isRunning) {
                running = isRunning
                removeCallbacks(tick)
                if (isRunning) {
                    elapsedSec = 0
                    postDelayed(tick, 1000L)
                }
            }
            invalidate()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(tick)
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            trackPaint.color = if (dark) Color.parseColor("#2B2B2E") else Color.parseColor("#E5E5EA")

            val timerStr = String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
            pctPaint.textSize = 13f * d
            canvas.drawText(timerStr, w - 4f * d, 16f * d, pctPaint)

            val zones = listOf(
                Triple("30–60", 30, 60),
                Triple("60–90", 60, 90),
                Triple("90–120", 90, 120),
                Triple("120–150", 120, 150),
                Triple("150–180", 150, 180)
            )
            val total = samples.size.coerceAtLeast(1)
            val rowTop = 28f * d
            val rowH = ((h - rowTop) / zones.size).coerceAtLeast(24f * d)
            val barLeft = 64f * d
            val barRight = w - 46f * d
            val barH = 10f * d
            labelPaint.textSize = 12f * d
            pctPaint.textSize = 12f * d

            zones.forEachIndexed { idx, (name, lo, hi) ->
                val cy = rowTop + idx * rowH + rowH * 0.5f
                val count = if (samples.isEmpty()) 0 else samples.count { it in lo until hi }
                val pct = if (samples.isEmpty()) 0 else (count * 100 / total)
                canvas.drawText(name, 2f * d, cy + 4f * d, labelPaint)
                rect.set(barLeft, cy - barH / 2f, barRight, cy + barH / 2f)
                canvas.drawRoundRect(rect, barH / 2f, barH / 2f, trackPaint)
                if (pct > 0) {
                    val fillW = ((barRight - barLeft) * (pct / 100f)).coerceAtLeast(barH)
                    rect.set(barLeft, cy - barH / 2f, (barLeft + fillW).coerceAtMost(barRight), cy + barH / 2f)
                    canvas.drawRoundRect(rect, barH / 2f, barH / 2f, fillPaint)
                }
                canvas.drawText("$pct %", w - 2f * d, cy + 4f * d, pctPaint)
            }
        }
    }

    /** Live-rotating native ColorOS 17 3D wireframe head view rendered directly inside a COUI card. */
    private class ColorOsHead3dView(context: Context) : View(context) {
        private var rotX = 0f // pitch
        private var rotY = 0f // roll
        private var rotZ = 0f // yaw
        private var hasPose = false
        private val wirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(135, 220, 220, 225)
        }
        private val axisX = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF453A") }
        private val axisY = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#32D74B") }
        private val axisZ = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0A84FF") }
        private val nosePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3D9EB0") }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#8E8E93") }
        private val degPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.RIGHT }
        private val poly = Path()

        fun setPose(x: Float, y: Float, z: Float) {
            rotX = x
            rotY = y
            rotZ = z
            hasPose = true
            invalidate()
        }

        private fun project(px: Float, py: Float, pz: Float, cx: Float, cy: Float, scale: Float): Pair<Float, Float> {
            // Apply Z (yaw), X (pitch), Y (roll) rotation
            val cz = kotlin.math.cos(rotZ); val sz = kotlin.math.sin(rotZ)
            val x1 = px * cz - py * sz
            val y1 = px * sz + py * cz
            val z1 = pz

            val cxr = kotlin.math.cos(rotX); val sxr = kotlin.math.sin(rotX)
            val x2 = x1
            val y2 = y1 * cxr - z1 * sxr
            val z2 = y1 * sxr + z1 * cxr

            val cyr = kotlin.math.cos(rotY); val syr = kotlin.math.sin(rotY)
            val x3 = x2 * cyr + z2 * syr
            val y3 = y2
            val z3 = -x2 * syr + z2 * cyr

            // Perspective projection looking from +Y towards origin
            val dist = 3.6f
            val persp = dist / (dist - y3).coerceAtLeast(1.2f)
            return Pair(cx + x3 * scale * persp, cy - z3 * scale * persp)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.48f
            val cy = h * 0.54f
            val scale = (h * 0.28f).coerceAtMost(w * 0.22f)

            wirePaint.strokeWidth = 1.15f * d
            // Draw 6 meridians
            for (m in 0 until 6) {
                val phi = m * Math.PI.toFloat() / 6f
                poly.reset()
                for (s in 0..24) {
                    val theta = s * (2f * Math.PI.toFloat()) / 24f
                    val x = kotlin.math.sin(theta) * kotlin.math.cos(phi) * 0.85f
                    val y = kotlin.math.sin(theta) * kotlin.math.sin(phi) * 0.92f
                    val z = kotlin.math.cos(theta) * 1.15f
                    val (sx, sy) = project(x, y, z, cx, cy, scale)
                    if (s == 0) poly.moveTo(sx, sy) else poly.lineTo(sx, sy)
                }
                canvas.drawPath(poly, wirePaint)
            }
            // Draw 4 latitudes
            for (lat in floatArrayOf(-0.65f, -0.22f, 0.22f, 0.65f)) {
                val r = kotlin.math.sqrt((1f - lat * lat).coerceAtLeast(0.01f))
                poly.reset()
                for (s in 0..24) {
                    val phi = s * (2f * Math.PI.toFloat()) / 24f
                    val (sx, sy) = project(r * kotlin.math.cos(phi) * 0.85f, r * kotlin.math.sin(phi) * 0.92f, lat * 1.15f, cx, cy, scale)
                    if (s == 0) poly.moveTo(sx, sy) else poly.lineTo(sx, sy)
                }
                canvas.drawPath(poly, wirePaint)
            }

            // Coordinate axes
            val (ox, oy) = project(0f, 0f, 0f, cx, cy, scale)
            val (xx, xy) = project(1.3f, 0f, 0f, cx, cy, scale)
            val (yx, yy) = project(0f, 1.3f, 0f, cx, cy, scale)
            val (zx, zy) = project(0f, 0f, 1.45f, cx, cy, scale)
            axisX.strokeWidth = 2.2f * d; axisY.strokeWidth = 2.2f * d; axisZ.strokeWidth = 2.2f * d
            canvas.drawLine(ox, oy, xx, xy, axisX)
            canvas.drawLine(ox, oy, yx, yy, axisY)
            canvas.drawLine(ox, oy, zx, zy, axisZ)

            // Nose dot on front (+Y)
            val (nx, ny) = project(0f, 0.98f, 0.05f, cx, cy, scale)
            canvas.drawCircle(nx, ny, 7f * d, nosePaint)

            // Live angle readouts
            textPaint.textSize = 11.5f * d
            canvas.drawText(if (hasPose) "LIVE" else "WAITING…", 6f * d, 16f * d, textPaint)
            degPaint.textSize = 11.5f * d
            val yawDeg = Math.toDegrees(rotZ.toDouble())
            val pitchDeg = Math.toDegrees(rotX.toDouble())
            val rollDeg = Math.toDegrees(rotY.toDouble())
            degPaint.color = Color.parseColor("#0A84FF")
            canvas.drawText(String.format(Locale.US, "yaw %+.1f°", yawDeg), w - 6f * d, 16f * d, degPaint)
            degPaint.color = Color.parseColor("#FF453A")
            canvas.drawText(String.format(Locale.US, "pitch %+.1f°", pitchDeg), w - 6f * d, 32f * d, degPaint)
            degPaint.color = Color.parseColor("#32D74B")
            canvas.drawText(String.format(Locale.US, "roll %+.1f°", rollDeg), w - 6f * d, 48f * d, degPaint)
        }
    }

    /** Native ColorOS 17 circular Record / Stop button + live timer (NO switch toggle). */
    private class ColorOsRecorderView(context: Context) : LinearLayout(context) {
        var onToggle: ((Boolean) -> Unit)? = null
        private var recording = false
        private var l2capConnected = false
        private var elapsedSec = 0
        private val timerTv: TextView
        private val btnView: View
        private val statusTv: TextView
        private val tick = object : Runnable {
            override fun run() {
                if (!recording) return
                elapsedSec++
                timerTv.text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
                postDelayed(this, 1000L)
            }
        }

        private fun isNightMode(): Boolean =
            (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            val d = context.resources.displayMetrics.density
            timerTv = TextView(context).apply {
                text = "00:00"
                textSize = 28f
                setTextColor(if (isNightMode()) Color.WHITE else Color.parseColor("#1C1C1E"))
                gravity = Gravity.CENTER
            }
            addView(timerTv)

            btnView = object : View(context) {
                private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
                private val rr = RectF()
                override fun onDraw(canvas: Canvas) {
                    val cx = width / 2f
                    val cy = height / 2f
                    val rad = width / 2f
                    val canRecord = recording || l2capConnected
                    bgPaint.color = when {
                        recording -> Color.parseColor("#FF3B30")
                        l2capConnected -> Color.parseColor("#3D9EB0")
                        isNightMode() -> Color.parseColor("#3A3A3C")
                        else -> Color.parseColor("#D1D1D6")
                    }
                    iconPaint.color = if (canRecord) Color.WHITE else Color.argb(120, 255, 255, 255)
                    canvas.drawCircle(cx, cy, rad, bgPaint)
                    if (recording) {
                        val s = rad * 0.42f
                        rr.set(cx - s, cy - s, cx + s, cy + s)
                        canvas.drawRoundRect(rr, 4f * d, 4f * d, iconPaint)
                    } else {
                        canvas.drawCircle(cx, cy, rad * 0.34f, iconPaint)
                    }
                }
            }.apply {
                val sz = (62f * d).roundToInt()
                layoutParams = LayoutParams(sz, sz).apply { topMargin = (10f * d).roundToInt() }
                isClickable = true
                setOnClickListener {
                    if (!recording && !l2capConnected) return@setOnClickListener
                    val next = !recording
                    setRecording(next)
                    onToggle?.invoke(next)
                }
            }
            addView(btnView)

            statusTv = TextView(context).apply {
                textSize = 12.5f
                setTextColor(Color.parseColor("#8E8E93"))
                gravity = Gravity.CENTER
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (8f * d).roundToInt()
                }
            }
            addView(statusTv)
            refreshStatusText()
        }

        private fun refreshStatusText() {
            val canRecord = recording || l2capConnected
            timerTv.alpha = if (canRecord) 1f else 0.42f
            btnView.isEnabled = canRecord
            statusTv.text = when {
                recording -> if (isDe()) "Aufnahme läuft…" else "Recording…"
                !l2capConnected -> if (isDe()) "AirPods verbinden, um aufzunehmen" else "Connect AirPods to record"
                else -> if (isDe()) "Tippen zum Aufnehmen" else "Tap to record"
            }
            btnView.invalidate()
        }

        fun setL2capConnected(connected: Boolean) {
            if (l2capConnected == connected) return
            l2capConnected = connected
            refreshStatusText()
        }

        fun setRecording(active: Boolean) {
            val changed = recording != active
            recording = active
            removeCallbacks(tick)
            if (active) {
                if (changed) elapsedSec = 0
                timerTv.text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
                postDelayed(tick, 1000L)
            } else {
                elapsedSec = 0
                timerTv.text = "00:00"
            }
            refreshStatusText()
        }
    }

    /**
     * Interactive native ColorOS 17 Find My map card rendered directly inside AirpodsSettingActivity COUI:
     * supports finger panning, two-finger pinch-to-zoom, tap to expand/collapse, and draws the exact
     * ColorOS white-circle + blue location pin marker at the AirPods' coordinates.
     */
    private class ColorOsFindMyMapView(context: Context) : View(context) {
        private var pinLat = 51.163375
        private var pinLon = 10.447683
        private var viewLat = 51.163375
        private var viewLon = 10.447683
        private var zoomFloat = 15.5f
        private var hasPin = false
        private var expanded = false
        private var isPanning = false
        private var isPinching = false
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var lastPinchSpan = 0f
        private var lastMidX = 0f
        private var lastMidY = 0f
        private var moved = false
        private val tiles = LinkedHashMap<String, android.graphics.Bitmap>(96, 0.75f, true)
        private val loadingKeys = HashSet<String>()
        private val clipPath = Path()
        private val rect = RectF()
        private val srcRect = android.graphics.Rect()
        private val zoomInRect = RectF()
        private val zoomOutRect = RectF()
        private val recenterRect = RectF()
        private val expandRect = RectF()
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(46, 22, 119, 255) }
        private val haloStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(95, 22, 119, 255)
        }
        private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(85, 0, 0, 0) }
        private val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1677FF") }
        private val pinPath = Path()
        private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glassStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val darkMapFilter by lazy {
            val invert = android.graphics.ColorMatrix(
                floatArrayOf(
                    -1f, 0f, 0f, 0f, 255f,
                    0f, -1f, 0f, 0f, 255f,
                    0f, 0f, -1f, 0f, 255f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            // 180-degree luminance-preserving hue rotation keeps water blue & parks green
            val hue180 = android.graphics.ColorMatrix(
                floatArrayOf(
                    -0.574f, 1.430f, 0.144f, 0f, 0f,
                    0.426f, 0.430f, 0.144f, 0f, 0f,
                    0.426f, 1.430f, -0.856f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val sat = android.graphics.ColorMatrix().apply { setSaturation(0.72f) }
            val tone = android.graphics.ColorMatrix(
                floatArrayOf(
                    0.86f, 0f, 0f, 0f, 16f,
                    0f, 0.87f, 0f, 0f, 19f,
                    0f, 0f, 0.90f, 0f, 24f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val combined = android.graphics.ColorMatrix()
            combined.postConcat(invert)
            combined.postConcat(hue180)
            combined.postConcat(sat)
            combined.postConcat(tone)
            android.graphics.ColorMatrixColorFilter(combined)
        }
        private val lightMapFilter by lazy {
            val sat = android.graphics.ColorMatrix().apply { setSaturation(0.82f) }
            android.graphics.ColorMatrixColorFilter(sat)
        }

        private fun isDarkTheme(): Boolean =
            (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES

        fun setLocation(newLat: Double, newLon: Double, valid: Boolean) {
            val pinChanged = !hasPin ||
                kotlin.math.abs(newLat - pinLat) > 1e-6 ||
                kotlin.math.abs(newLon - pinLon) > 1e-6
            pinLat = newLat
            pinLon = newLon
            hasPin = valid
            if (pinChanged && !isPanning && !isPinching) {
                viewLat = newLat
                viewLon = newLon
            }
            invalidate()
        }

        private fun lonToTileX(lonDeg: Double, zoom: Int): Double =
            (lonDeg + 180.0) / 360.0 * (1 shl zoom)

        private fun tileXToLon(tx: Double, zoom: Int): Double =
            tx / (1 shl zoom) * 360.0 - 180.0

        private fun latToTileY(latDeg: Double, zoom: Int): Double {
            val rad = Math.toRadians(latDeg)
            return (1.0 - kotlin.math.ln(kotlin.math.tan(rad) + 1.0 / kotlin.math.cos(rad)) / Math.PI) / 2.0 * (1 shl zoom)
        }

        private fun tileYToLat(ty: Double, zoom: Int): Double {
            val n = Math.PI - 2.0 * Math.PI * ty / (1 shl zoom)
            return Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(n)))
        }

        private fun ensureTile(z: Int, tx: Int, ty: Int) {
            val maxT = (1 shl z) - 1
            if (tx < 0 || ty < 0 || tx > maxT || ty > maxT) return
            val key = "osm/$z/$tx/$ty"
            if (tiles.containsKey(key) || loadingKeys.contains(key)) return
            loadingKeys.add(key)
            Thread {
                val bmp = runCatching {
                    val url = java.net.URL("https://tile.openstreetmap.org/$z/$tx/$ty.png")
                    val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                        setRequestProperty("User-Agent", "LibrePodsColorOS/1.0")
                        connectTimeout = 5000
                        readTimeout = 5000
                    }
                    conn.inputStream.use { stream -> android.graphics.BitmapFactory.decodeStream(stream) }
                }.getOrNull()
                post {
                    loadingKeys.remove(key)
                    if (bmp != null) {
                        if (tiles.size >= 96) {
                            val iter = tiles.entries.iterator()
                            repeat(24) { if (iter.hasNext()) { iter.next(); iter.remove() } }
                        }
                        tiles[key] = bmp
                        invalidate()
                    }
                }
            }.start()
        }

        private fun pinchSpan(event: MotionEvent): Float {
            val dx = event.getX(0) - event.getX(1)
            val dy = event.getY(0) - event.getY(1)
            return kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(12f)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val d = resources.displayMetrics.density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    activePointerId = event.getPointerId(0)
                    downX = event.x
                    downY = event.y
                    lastX = event.x
                    lastY = event.y
                    moved = false
                    isPanning = true
                    isPinching = false
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (event.pointerCount >= 2) {
                        isPinching = true
                        isPanning = false
                        moved = true
                        lastPinchSpan = pinchSpan(event)
                        lastMidX = (event.getX(0) + event.getX(1)) * 0.5f
                        lastMidY = (event.getY(0) + event.getY(1)) * 0.5f
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (isPinching && event.pointerCount >= 2) {
                        val span = pinchSpan(event)
                        val midX = (event.getX(0) + event.getX(1)) * 0.5f
                        val midY = (event.getY(0) + event.getY(1)) * 0.5f
                        val scaleFactor = (span / lastPinchSpan).coerceIn(0.6f, 1.65f)
                        val w = width.toDouble().coerceAtLeast(1.0)
                        val h = height.toDouble().coerceAtLeast(1.0)

                        val zBefore = zoomFloat.roundToInt().coerceIn(3, 18)
                        val tileBefore = 256.0 * d * 0.78 * Math.pow(2.0, (zoomFloat - zBefore).toDouble())
                        val focusTx = lonToTileX(viewLon, zBefore) + (lastMidX - w / 2.0) / tileBefore
                        val focusTy = latToTileY(viewLat, zBefore) + (lastMidY - h / 2.0) / tileBefore
                        val focusLon = tileXToLon(focusTx, zBefore)
                        val focusLat = tileYToLat(focusTy, zBefore)

                        val deltaZ = (kotlin.math.ln(scaleFactor.toDouble()) / kotlin.math.ln(2.0)).toFloat()
                        zoomFloat = (zoomFloat + deltaZ).coerceIn(3f, 18f)

                        val zAfter = zoomFloat.roundToInt().coerceIn(3, 18)
                        val tileAfter = 256.0 * d * 0.78 * Math.pow(2.0, (zoomFloat - zAfter).toDouble())
                        val newCenterTx = lonToTileX(focusLon, zAfter) - (midX - w / 2.0) / tileAfter
                        val newCenterTy = latToTileY(focusLat, zAfter) - (midY - h / 2.0) / tileAfter
                        viewLon = tileXToLon(newCenterTx, zAfter).coerceIn(-179.9, 179.9)
                        viewLat = tileYToLat(newCenterTy, zAfter).coerceIn(-85.0, 85.0)

                        lastPinchSpan = span
                        lastMidX = midX
                        lastMidY = midY
                        invalidate()
                        return true
                    }
                    if (!isPinching && isPanning) {
                        val idx = event.findPointerIndex(activePointerId)
                        if (idx >= 0) {
                            val px = event.getX(idx)
                            val py = event.getY(idx)
                            val dx = px - lastX
                            val dy = py - lastY
                            if (kotlin.math.hypot((px - downX).toDouble(), (py - downY).toDouble()) > 8f * d) {
                                moved = true
                            }
                            if (moved) {
                                val z = zoomFloat.roundToInt().coerceIn(3, 18)
                                val tileSize = 256.0 * d * 0.78 * Math.pow(2.0, (zoomFloat - z).toDouble())
                                val newTx = lonToTileX(viewLon, z) - dx / tileSize
                                val newTy = latToTileY(viewLat, z) - dy / tileSize
                                viewLon = tileXToLon(newTx, z).coerceIn(-179.9, 179.9)
                                viewLat = tileYToLat(newTy, z).coerceIn(-85.0, 85.0)
                                invalidate()
                            }
                            lastX = px
                            lastY = py
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val liftedIdx = event.actionIndex
                    if (event.pointerCount <= 2) {
                        isPinching = false
                        val remainIdx = if (liftedIdx == 0) 1 else 0
                        if (remainIdx < event.pointerCount) {
                            activePointerId = event.getPointerId(remainIdx)
                            lastX = event.getX(remainIdx)
                            lastY = event.getY(remainIdx)
                            isPanning = true
                        }
                    } else {
                        // Still 2+ fingers remaining: re-anchor pinch on the first two remaining pointers
                        val p0 = if (liftedIdx == 0) 1 else 0
                        val p1 = if (liftedIdx <= 1) 2 else 1
                        val dx = event.getX(p0) - event.getX(p1)
                        val dy = event.getY(p0) - event.getY(p1)
                        lastPinchSpan = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(12f)
                        lastMidX = (event.getX(p0) + event.getX(p1)) * 0.5f
                        lastMidY = (event.getY(p0) + event.getY(p1)) * 0.5f
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    isPanning = false
                    isPinching = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (event.actionMasked == MotionEvent.ACTION_UP && !moved) {
                        val tx = event.x
                        val ty = event.y
                        when {
                            zoomInRect.contains(tx, ty) -> {
                                zoomFloat = (zoomFloat + 1f).coerceIn(3f, 18f)
                                invalidate()
                            }
                            zoomOutRect.contains(tx, ty) -> {
                                zoomFloat = (zoomFloat - 1f).coerceIn(3f, 18f)
                                invalidate()
                            }
                            hasPin && recenterRect.contains(tx, ty) -> {
                                viewLat = pinLat
                                viewLon = pinLon
                                zoomFloat = 15.5f
                                invalidate()
                            }
                            else -> {
                                expanded = !expanded
                                val targetH = ((if (expanded) 480f else 240f) * d).roundToInt()
                                layoutParams = layoutParams?.apply { height = targetH }
                                requestLayout()
                            }
                        }
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun drawFallbackParentTile(
            canvas: Canvas,
            style: String,
            z: Int,
            tx: Int,
            ty: Int,
            dst: RectF
        ): Boolean {
            for (step in 1..2) {
                val pz = z - step
                if (pz < 3) break
                val ptx = tx shr step
                val pty = ty shr step
                val parentBmp = tiles["$style/$pz/$ptx/$pty"] ?: continue
                val div = 1 shl step
                val subX = tx and (div - 1)
                val subY = ty and (div - 1)
                val cellW = parentBmp.width / div
                val cellH = parentBmp.height / div
                srcRect.set(subX * cellW, subY * cellH, (subX + 1) * cellW, (subY + 1) * cellH)
                canvas.drawBitmap(parentBmp, srcRect, dst, tilePaint)
                return true
            }
            return false
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val dark = isDarkTheme()
            val style = "osm"
            tilePaint.colorFilter = if (dark) darkMapFilter else lightMapFilter
            bgPaint.color = if (dark) Color.parseColor("#16191F") else Color.parseColor("#ECEFF3")
            borderPaint.color = if (dark) Color.argb(34, 255, 255, 255) else Color.argb(24, 0, 0, 0)
            borderPaint.strokeWidth = 1f * d
            glassPaint.color = if (dark) Color.argb(214, 26, 28, 33) else Color.argb(232, 255, 255, 255)
            glassStrokePaint.color = if (dark) Color.argb(46, 255, 255, 255) else Color.argb(26, 0, 0, 0)
            glassStrokePaint.strokeWidth = 1f * d
            val fg = if (dark) Color.WHITE else Color.parseColor("#1A1C1E")
            iconPaint.color = fg
            iconPaint.strokeWidth = 1.8f * d
            textPaint.color = fg
            textPaint.textAlign = Paint.Align.CENTER

            val radius = 20f * d
            val save = canvas.save()
            clipPath.reset()
            rect.set(0f, 0f, w, h)
            clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
            canvas.clipPath(clipPath)
            canvas.drawRect(rect, bgPaint)

            val z = zoomFloat.roundToInt().coerceIn(3, 18)
            val tileSize = (256f * d * 0.78f * Math.pow(2.0, (zoomFloat - z).toDouble()).toFloat())
            val centerXTile = lonToTileX(viewLon, z)
            val centerYTile = latToTileY(viewLat, z)
            val baseX = kotlin.math.floor(centerXTile).toInt()
            val baseY = kotlin.math.floor(centerYTile).toInt()
            val fracX = (centerXTile - baseX).toFloat()
            val fracY = (centerYTile - baseY).toFloat()
            val originX = w / 2f - fracX * tileSize
            val originY = h / 2f - fracY * tileSize

            for (dx in -3..3) {
                for (dy in -3..3) {
                    val tx = baseX + dx
                    val ty = baseY + dy
                    val left = originX + dx * tileSize
                    val top = originY + dy * tileSize
                    if (left + tileSize < 0 || left > w || top + tileSize < 0 || top > h) continue
                    rect.set(left, top, left + tileSize + 1f, top + tileSize + 1f)
                    val bmp = tiles["$style/$z/$tx/$ty"]
                    if (bmp != null) {
                        canvas.drawBitmap(bmp, null, rect, tilePaint)
                    } else {
                        drawFallbackParentTile(canvas, style, z, tx, ty, rect)
                        ensureTile(z, tx, ty)
                    }
                }
            }

            // ColorOS 17 glowing halo + white badge + blue pin marker at (pinLat, pinLon)
            if (hasPin) {
                val pinTx = lonToTileX(pinLon, z)
                val pinTy = latToTileY(pinLat, z)
                val cx = w / 2f + ((pinTx - centerXTile) * tileSize).toFloat()
                val cy = h / 2f + ((pinTy - centerYTile) * tileSize).toFloat()
                val haloR = 30f * d
                canvas.drawCircle(cx, cy, haloR, haloPaint)
                haloStrokePaint.strokeWidth = 1.2f * d
                canvas.drawCircle(cx, cy, haloR, haloStrokePaint)
                val r = 18.5f * d
                canvas.drawCircle(cx, cy + 2f * d, r + 1.5f * d, shadowPaint)
                canvas.drawCircle(cx, cy, r, whitePaint)
                val pr = 7.2f * d
                val py = cy - 2.2f * d
                pinPath.reset()
                pinPath.addCircle(cx, py, pr, Path.Direction.CW)
                pinPath.moveTo(cx - pr * 0.88f, py + pr * 0.45f)
                pinPath.lineTo(cx, cy + 9.4f * d)
                pinPath.lineTo(cx + pr * 0.88f, py + pr * 0.45f)
                pinPath.close()
                canvas.drawPath(pinPath, pinPaint)
                canvas.drawCircle(cx, py, 2.7f * d, whitePaint)
            }

            // Top-right ColorOS 17 frosted +/- zoom pill
            val zPillW = 36f * d
            val zPillH = 74f * d
            val zRight = w - 12f * d
            val zTop = 12f * d
            rect.set(zRight - zPillW, zTop, zRight, zTop + zPillH)
            zoomInRect.set(rect.left - 4f * d, rect.top - 4f * d, rect.right + 4f * d, rect.centerY())
            zoomOutRect.set(rect.left - 4f * d, rect.centerY(), rect.right + 4f * d, rect.bottom + 4f * d)
            canvas.drawRoundRect(rect, 18f * d, 18f * d, glassPaint)
            canvas.drawRoundRect(rect, 18f * d, 18f * d, glassStrokePaint)
            // Divider
            canvas.drawLine(rect.left + 8f * d, rect.centerY(), rect.right - 8f * d, rect.centerY(), glassStrokePaint)
            // Plus icon
            val pcx = rect.centerX()
            val pcy = rect.top + zPillH * 0.25f
            val arm = 5.5f * d
            canvas.drawLine(pcx - arm, pcy, pcx + arm, pcy, iconPaint)
            canvas.drawLine(pcx, pcy - arm, pcx, pcy + arm, iconPaint)
            // Minus icon
            val mcy = rect.top + zPillH * 0.75f
            canvas.drawLine(pcx - arm, mcy, pcx + arm, mcy, iconPaint)

            // Bottom-left ColorOS 17 frosted Recenter button (crosshair icon)
            if (hasPin) {
                val btnSize = 36f * d
                recenterRect.set(12f * d, h - 12f * d - btnSize, 12f * d + btnSize, h - 12f * d)
                canvas.drawRoundRect(recenterRect, btnSize / 2f, btnSize / 2f, glassPaint)
                canvas.drawRoundRect(recenterRect, btnSize / 2f, btnSize / 2f, glassStrokePaint)
                val rcx = recenterRect.centerX()
                val rcy = recenterRect.centerY()
                val cr = 6.2f * d
                canvas.drawCircle(rcx, rcy, cr, iconPaint)
                val tick = 3.2f * d
                canvas.drawLine(rcx, rcy - cr - tick, rcx, rcy - cr, iconPaint)
                canvas.drawLine(rcx, rcy + cr, rcx, rcy + cr + tick, iconPaint)
                canvas.drawLine(rcx - cr - tick, rcy, rcx - cr, rcy, iconPaint)
                canvas.drawLine(rcx + cr, rcy, rcx + cr + tick, rcy, iconPaint)
            } else {
                recenterRect.setEmpty()
            }

            // Bottom-right ColorOS 17 frosted Expand / Collapse pill
            textPaint.textSize = 12f * d
            val hint = if (expanded) (if (isDe()) "Verkleinern" else "Collapse") else (if (isDe()) "Vergrößern" else "Expand")
            val tw = textPaint.measureText(hint)
            val pillH = 34f * d
            expandRect.set(w - tw - 28f * d, h - 12f * d - pillH, w - 12f * d, h - 12f * d)
            canvas.drawRoundRect(expandRect, pillH / 2f, pillH / 2f, glassPaint)
            canvas.drawRoundRect(expandRect, pillH / 2f, pillH / 2f, glassStrokePaint)
            val fm = textPaint.fontMetrics
            val ty = expandRect.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(hint, expandRect.centerX(), ty, textPaint)

            // Subtle ColorOS 17 hairline inner border
            rect.set(0.5f * d, 0.5f * d, w - 0.5f * d, h - 0.5f * d)
            canvas.drawRoundRect(rect, radius, radius, borderPaint)
            canvas.restoreToCount(save)
        }
    }

    private fun loadAirPodsIcon(ctx: Context, kind: String): Drawable? = runCatching {
        val resName = when (kind) {
            "case" -> "airpods_pro_box"
            "left" -> "airpods_pro_left"
            else -> "airpods_pro_right"
        }
        val resId = ctx.resources.getIdentifier(resName, "drawable", ctx.packageName)
        if (resId == 0) return@runCatching null
        val raw = ctx.getDrawable(resId) ?: return@runCatching null
        val d = ctx.resources.displayMetrics.density
        val box = (40f * d).roundToInt()
        val iw = raw.intrinsicWidth.takeIf { it > 0 } ?: box
        val ih = raw.intrinsicHeight.takeIf { it > 0 } ?: box
        val scale = minOf(box.toFloat() / iw, box.toFloat() / ih)
        val dw = (iw * scale).roundToInt().coerceAtLeast(1)
        val dh = (ih * scale).roundToInt().coerceAtLeast(1)
        val left = (box - dw) / 2
        val top = (box - dh) / 2
        val out = android.graphics.Bitmap.createBitmap(box, box, android.graphics.Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        raw.setBounds(left, top, left + dw, top + dh)
        raw.draw(c)
        android.graphics.drawable.BitmapDrawable(ctx.resources, out)
    }.getOrNull()

    /**
     * Native ColorOS 17 pill slider powered by ColorOS' genuine GPU RuntimeShader
     * (com.coui.appcompat.spotlight.a with SpotLightType.TYPE_SEEKBAR) for authentic
     * finger-tracking Contour Glow and press/release expansion animations.
     */
    private class ColorOsPillSliderView(
        context: Context,
        private val couiLoader: ClassLoader
    ) : View(context) {
        var minValue: Int = CHIME_RAW_MIN
        var maxValue: Int = CHIME_RAW_MAX
        var snapValue: Int = CHIME_RAW_DEFAULT
        var tickValues: IntArray = intArrayOf(20, 40, 60, 80, 100)
        var sliderEnabled: Boolean = true
            set(value) {
                field = value
                alpha = if (value) 1f else 0.38f
                invalidate()
            }
        var onValueChanged: ((Int) -> Unit)? = null
        var onValueCommitted: ((Int) -> Unit)? = null

        private var currentValue: Int = CHIME_RAW_DEFAULT
        private var lastHapticValue: Int = CHIME_RAW_DEFAULT
        private var pressProgress: Float = 0f
        private var pressAnim: ValueAnimator? = null
        private val rect = RectF()
        private val clipPath = Path()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val snapPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        // Real ColorOS 17 TYPE_SEEKBAR RuntimeShader Drawable (com.coui.appcompat.spotlight.a)
        private var spotDrawable: Drawable? = null
        private var spotOnTouch: Method? = null
        private var spotSetRadius: Method? = null
        private var spotEnter: Method? = null
        private var spotExit: Method? = null

        init {
            runCatching {
                val cls = couiLoader.loadClass("com.coui.appcompat.spotlight.a")
                val typeEnum = couiLoader.loadClass(
                    "com.coui.appcompat.spotlight.COUISpotLightEffect\$SpotLightType"
                )
                val seekBarType = typeEnum.getField("TYPE_SEEKBAR").get(null)
                val d = cls.getDeclaredConstructor().newInstance() as Drawable
                cls.getDeclaredMethod("m", Context::class.java, typeEnum).invoke(d, context, seekBarType)
                cls.getDeclaredMethod("g", java.lang.Boolean.TYPE).invoke(d, true)
                spotOnTouch = cls.getDeclaredMethod("f", MotionEvent::class.java)
                spotSetRadius = cls.getDeclaredMethod("h", java.lang.Float.TYPE)
                spotEnter = runCatching { cls.getDeclaredMethod("e") }.getOrNull()
                spotExit = runCatching { cls.getDeclaredMethod("d") }.getOrNull()
                d.callback = this
                spotDrawable = d
            }.onFailure { Log.w(TAG, "Native COUISpotLightEffect TYPE_SEEKBAR unavailable", it) }
        }

        override fun verifyDrawable(who: Drawable): Boolean =
            super.verifyDrawable(who) || who === spotDrawable

        fun setProgressValue(value: Int) {
            currentValue = value.coerceIn(minValue, maxValue)
            lastHapticValue = currentValue
            invalidate()
        }

        private fun animatePress(pressed: Boolean) {
            pressAnim?.cancel()
            pressAnim = ValueAnimator.ofFloat(pressProgress, if (pressed) 1f else 0f).apply {
                duration = if (pressed) 150L else 220L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    pressProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun isDark(): Boolean =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val viewH = height.toFloat()
            val baseH = 22f * d
            val expandedH = 28f * d
            val h = (baseH + (expandedH - baseH) * pressProgress).coerceAtMost(viewH)
            if (w <= h || h <= 0f) return
            val top = (viewH - h) / 2f
            val bottom = top + h
            val r = h / 2f
            val dark = isDark()

            val fraction = ((currentValue - minValue).toFloat() / (maxValue - minValue).coerceAtLeast(1)).coerceIn(0f, 1f)
            val fillRight = h + fraction * (w - h)

            // 1. Clean native ColorOS 17 capsule track
            rect.set(0f, top, w, bottom)
            trackPaint.color = if (dark) Color.parseColor("#2B2B2E") else Color.parseColor("#E5E5EA")
            canvas.drawRoundRect(rect, r, r, trackPaint)

            // 2. Clean ColorOS 17 teal active capsule fill
            rect.set(0f, top, fillRight, bottom)
            fillPaint.color = Color.parseColor("#3D9EB0")
            canvas.drawRoundRect(rect, r, r, fillPaint)

            // 3. Subtle step dots
            val thumbCx = fillRight - r
            val thumbCy = top + r
            val thumbRadius = h * (0.29f + 0.03f * pressProgress)
            for (tickRaw in tickValues) {
                val tickFrac = (tickRaw - minValue).toFloat() / (maxValue - minValue).coerceAtLeast(1)
                val tickX = r + tickFrac * (w - h)
                if (kotlin.math.abs(tickX - thumbCx) <= thumbRadius + 4f * d) continue
                snapPaint.color = if (tickX < thumbCx) {
                    Color.argb(95, 255, 255, 255)
                } else {
                    if (dark) Color.argb(65, 255, 255, 255) else Color.argb(55, 0, 0, 0)
                }
                canvas.drawCircle(tickX, thumbCy, 2f * d, snapPaint)
            }

            // 4. Crisp white circular thumb dot inside the right end of the active pill
            canvas.drawCircle(thumbCx, thumbCy, thumbRadius, thumbPaint)

            // 5. Genuine ColorOS 17 GPU RuntimeShader Contour Glow (TYPE_SEEKBAR)
            val spot = spotDrawable
            if (spot != null) {
                val itop = top.roundToInt()
                val ibottom = bottom.roundToInt()
                val iw = w.roundToInt()
                if (spot.bounds.left != 0 || spot.bounds.top != itop ||
                    spot.bounds.right != iw || spot.bounds.bottom != ibottom
                ) {
                    spot.setBounds(0, itop, iw, ibottom)
                    runCatching { spotSetRadius?.invoke(spot, r) }
                }
                val saveCount = canvas.save()
                clipPath.reset()
                rect.set(0f, top, w, bottom)
                clipPath.addRoundRect(rect, r, r, Path.Direction.CW)
                canvas.clipPath(clipPath)
                canvas.translate(0f, top)
                spot.draw(canvas)
                canvas.restoreToCount(saveCount)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!sliderEnabled) return false
            val d = resources.displayMetrics.density
            val w = width.toFloat()
            val h = 24f * d
            if (w <= h) return false
            val r = h / 2f

            // Forward live touch coordinates to ColorOS 17's native TYPE_SEEKBAR RuntimeShader
            spotDrawable?.let { spot ->
                runCatching {
                    val shifted = MotionEvent.obtain(event)
                    shifted.offsetLocation(0f, -(height - h) / 2f)
                    spotOnTouch?.invoke(spot, shifted)
                    shifted.recycle()
                }
            }

            fun valueFromX(x: Float): Int {
                val frac = ((x - r) / (w - h)).coerceIn(0f, 1f)
                val raw = (minValue + frac * (maxValue - minValue)).roundToInt().coerceIn(minValue, maxValue)
                return if (kotlin.math.abs(raw - snapValue) <= 1) snapValue else raw
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    animatePress(true)
                    spotDrawable?.let { spot ->
                        spot.state = intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled)
                        runCatching { spotEnter?.invoke(spot) }
                    }
                    val v = valueFromX(event.x)
                    if (v != currentValue) {
                        currentValue = v
                        lastHapticValue = v
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onValueChanged?.invoke(v)
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val v = valueFromX(event.x)
                    if (v != currentValue) {
                        currentValue = v
                        if (kotlin.math.abs(v - lastHapticValue) >= 4 || v == minValue || v == maxValue || v == snapValue) {
                            lastHapticValue = v
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        onValueChanged?.invoke(v)
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    animatePress(false)
                    spotDrawable?.let { spot ->
                        spot.state = intArrayOf(android.R.attr.state_enabled)
                        runCatching { spotExit?.invoke(spot) }
                    }
                    invalidate()
                    onValueCommitted?.invoke(currentValue)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    private fun isDe(): Boolean = Locale.getDefault().language.equals("de", ignoreCase = true)
    private fun loc(en: String, de: String): String = if (isDe()) de else en

    fun titleFor(subpage: String): String = when (subpage) {
        "press_and_hold" -> loc("Press & Hold", "Drücken & Halten")
        "call_control" -> loc("Call Controls", "Anrufsteuerung")
        "camera_control" -> loc("Camera Control", "Kamera-Steuerung")
        "microphone" -> loc("Microphone", "Mikrofon")
        "accessibility" -> loc("Accessibility", "Bedienungshilfen")
        "hearing_protection" -> loc("Hearing Protection", "Gehörschutz")
        "hearing_aid" -> loc("Hearing Aid", "Hörhilfe")
        "equalizer" -> loc("Equalizer", "Equalizer")
        "head_tracking" -> loc("Head Gestures", "Kopfgesten")
        "heart_rate" -> loc("Heart Rate", "Herzfrequenz")
        "workout" -> loc("Workout", "Workout")
        "recordings" -> loc("Recorder", "Aufnahme")
        "transparency" -> loc("Customize Transparency", "Transparenz anpassen")
        "find_my" -> "Find My"
        "find_my_nearby" -> "Find Nearby"
        "find_my_left_behind" -> "Notify When Left Behind"
        "find_my_sign_out" -> "Sign Out of iCloud"
        "version_info" -> loc("About & Version", "Info & Version")
        else -> "AirPods"
    }

    /**
     * Populates the native AirpodsSettingPreferencesFragment PreferenceScreen with real
     * COUIPreferenceCategory / COUISwitchPreference / COUIMarkPreference / COUIPreference
     * items so every subpage uses the exact same ColorOS 17 UI as the main page.
     *
     * Returns the list of injected top-level categories so they can be removed on back.
     */
    fun populate(
        ctx: Context,
        cl: ClassLoader,
        screen: Any,
        subpage: String,
        live: ColorOsPodsState?,
        onOpenFeature: (feature: String) -> Unit = {},
        onOpenSubpage: (subpage: String) -> Unit = {},
        onControlText: (kind: String, value: Int, text: String?) -> Unit = { _, _, _ -> },
        onControl: (kind: String, value: Int) -> Unit
    ): List<Any> {
        val catCls = cl.loadClass("com.coui.appcompat.preference.COUIPreferenceCategory")
        val prefCls = cl.loadClass("com.coui.appcompat.preference.COUIPreference")
        val switchCls = cl.loadClass("com.coui.appcompat.preference.COUISwitchPreference")
        val markCls = runCatching { cl.loadClass("com.coui.appcompat.preference.COUIMarkPreference") }
            .getOrDefault(prefCls)

        val l2capConnected = live?.isConnected == true
        val createdCats = mutableListOf<Any>()

        fun newPref(cls: Class<*>): Any =
            runCatching {
                cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
                    .newInstance(ctx, null)
            }.getOrElse {
                cls.getConstructor(Context::class.java).newInstance(ctx)
            }

        fun makeCat(key: String, order: Int, title: String? = null): Any {
            val c = newPref(catCls).apply {
                setKey(this, key)
                setOrder(this, order)
                if (!title.isNullOrBlank()) setTitle(this, title)
            }
            addPref(cl, screen, c)
            createdCats.add(c)
            return c
        }

        fun addSwitch(
            cat: Any,
            key: String,
            order: Int,
            title: String,
            summary: String?,
            checked: Boolean,
            enabled: Boolean,
            kind: String
        ): Any {
            val p = newPref(switchCls).apply {
                setKey(this, key)
                setTitle(this, title)
                if (!summary.isNullOrBlank()) setSummary(this, summary)
                setPersistent(this, false)
                setIconSpaceReserved(this, false)
                setChecked(this, checked)
                setEnabled(this, enabled)
                setOrder(this, order)
                setOnChange(this, cl) { v ->
                    onControl(kind, if (v) 1 else 0)
                    true
                }
            }
            addPref(cl, cat, p)
            return p
        }

        fun addRadioGroup(
            cat: Any,
            keyPrefix: String,
            options: List<Pair<String, String?>>,
            initial: Int,
            enabled: Boolean,
            onPick: (Int) -> Unit
        ) {
            val prefs = mutableListOf<Any>()
            options.forEachIndexed { idx, (label, sub) ->
                val p = newPref(markCls).apply {
                    setKey(this, "${keyPrefix}_$idx")
                    setTitle(this, label)
                    if (!sub.isNullOrBlank()) setSummary(this, sub)
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setChecked(this, idx == initial)
                    setEnabled(this, enabled)
                    setOrder(this, idx + 1)
                    setOnClick(this, cl) {
                        prefs.forEachIndexed { i, item -> setChecked(item, i == idx) }
                        onPick(idx)
                    }
                }
                prefs.add(p)
                addPref(cl, cat, p)
            }
        }

        fun addInfoRow(cat: Any, key: String, order: Int, title: String, value: String) {
            val p = newPref(prefCls).apply {
                setKey(this, key)
                setTitle(this, title)
                setSummary(this, value)
                setPersistent(this, false)
                setIconSpaceReserved(this, false)
                setOrder(this, order)
            }
            addPref(cl, cat, p)
        }

        when (subpage) {
            "press_and_hold" -> {
                val leftCat = makeCat("lp_sp_left", 10, loc("Left", "Links"))
                addRadioGroup(
                    leftCat, "lp_sp_left_opt",
                    listOf(
                        loc("Noise Control", "Geräuschkontrolle") to null,
                        loc("Digital Assistant", "Sprachassistent") to null
                    ),
                    live?.leftLongPress ?: 0,
                    l2capConnected
                ) { onControl("left_lp", it) }

                val rightCat = makeCat("lp_sp_right", 20, loc("Right", "Rechts"))
                addRadioGroup(
                    rightCat, "lp_sp_right_opt",
                    listOf(
                        loc("Noise Control", "Geräuschkontrolle") to null,
                        loc("Digital Assistant", "Sprachassistent") to null
                    ),
                    live?.rightLongPress ?: 0,
                    l2capConnected
                ) { onControl("right_lp", it) }

                val mask = live?.cycleMask ?: 0x0E
                localCycleMask = mask
                cyclePrefRefs.clear()
                val cycleCat = makeCat("lp_sp_cycle", 30, loc("Noise Control Cycle", "Zyklus-Modi"))
                fun addCycleSwitch(key: String, order: Int, title: String, bit: Int, kind: String) {
                    val p = newPref(switchCls).apply {
                        setKey(this, key)
                        setTitle(this, title)
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setChecked(this, (localCycleMask and bit) != 0)
                        setEnabled(this, l2capConnected)
                        setOrder(this, order)
                        setOnChange(this, cl) { v ->
                            if (!v) {
                                val next = localCycleMask and bit.inv()
                                if (Integer.bitCount(next and 0x0F) < 2) {
                                    // AirPods require at least 2 listening modes in the cycle
                                    return@setOnChange false
                                }
                                localCycleMask = next
                            } else {
                                localCycleMask = localCycleMask or bit
                            }
                            onControl(kind, if (v) 1 else 0)
                            true
                        }
                    }
                    addPref(cl, cycleCat, p)
                    cyclePrefRefs[bit] = java.lang.ref.WeakReference(p)
                }
                addCycleSwitch("lp_sp_c_anc", 1, loc("Noise Cancellation", "Geräuschunterdrückung"), 0x02, "cycle_anc")
                addCycleSwitch("lp_sp_c_adp", 2, loc("Adaptive", "Adaptiv"), 0x08, "cycle_adp")
                addCycleSwitch("lp_sp_c_trp", 3, loc("Transparency", "Transparenz"), 0x04, "cycle_trp")
                if (live?.allowOffMode == true) {
                    addCycleSwitch("lp_sp_c_off", 4, loc("Off", "Aus"), 0x01, "cycle_off")
                }
            }
            "call_control" -> {
                val cat = makeCat("lp_sp_call", 10, loc("Mute & Unmute", "Stummschalten"))
                addRadioGroup(
                    cat, "lp_sp_call_opt",
                    listOf(
                        loc("Press once", "Einmal drücken") to loc("Press twice ends call", "Zweimal drücken beendet den Anruf"),
                        loc("Press twice", "Zweimal drücken") to loc("Press once ends call", "Einmal drücken beendet den Anruf")
                    ),
                    if (live?.callFlipped == true) 1 else 0,
                    l2capConnected
                ) { onControl("call_flipped", it) }
            }
            "camera_control" -> {
                val cat = makeCat("lp_sp_camera", 10, loc("Camera Control", "Kamera-Steuerung"))
                addRadioGroup(
                    cat, "lp_sp_camera_opt",
                    listOf(
                        loc("Off", "Aus") to null,
                        loc("Press once", "Einmal drücken") to loc(
                            "Press the stem once while the camera app is open to take a photo or start/stop recording.",
                            "Einmal auf den Stiel drücken, während die Kamera-App geöffnet ist, um auszulösen."
                        ),
                        loc("Press and hold", "Drücken und halten") to loc(
                            "Press and hold the stem while the camera app is open to take a photo or start/stop recording.",
                            "Stiel gedrückt halten, während die Kamera-App geöffnet ist, um auszulösen."
                        )
                    ),
                    (live?.cameraAction ?: 0).coerceIn(0, 2),
                    l2capConnected
                ) { onControl("camera_action", it) }
            }
            "microphone" -> {
                val cat = makeCat("lp_sp_mic", 10)
                addRadioGroup(
                    cat, "lp_sp_mic_opt",
                    listOf(
                        loc("Automatically Switch", "Automatisch wechseln") to null,
                        loc("Always Right", "Immer rechts") to null,
                        loc("Always Left", "Immer links") to null
                    ),
                    live?.micMode ?: 0,
                    l2capConnected
                ) { onControl("mic_mode", it) }
            }
            "accessibility" -> {
                val speedCat = makeCat("lp_sp_speed", 10, loc("Press Speed", "Drucktempo"))
                addRadioGroup(
                    speedCat, "lp_sp_speed_opt",
                    listOf(
                        loc("Default", "Standard") to null,
                        loc("Slower", "Langsamer") to null,
                        loc("Slowest", "Am langsamsten") to null
                    ),
                    live?.pressSpeed ?: 0,
                    l2capConnected
                ) { onControl("press_speed", it) }

                val holdCat = makeCat("lp_sp_hold", 20, loc("Press and Hold Duration", "Gedrückt-halten-Dauer"))
                addRadioGroup(
                    holdCat, "lp_sp_hold_opt",
                    listOf(
                        loc("Default", "Standard") to null,
                        loc("Shorter", "Kürzer") to null,
                        loc("Shortest", "Am kürzesten") to null
                    ),
                    live?.holdDuration ?: 0,
                    l2capConnected
                ) { onControl("hold_duration", it) }

                val audioCat = makeCat("lp_sp_audio", 30, loc("Audio & Controls", "Audio & Bedienung"))
                addSwitch(
                    audioCat, "lp_sp_one_bud", 1,
                    loc("Noise Cancellation with One AirPod", "ANC mit einem AirPod"),
                    null, live?.oneBudAnc == true, l2capConnected, "one_bud_anc"
                )
                addSwitch(
                    audioCat, "lp_sp_vol_swipe", 2,
                    loc("Volume Control", "Lautstärke-Wischsteuerung"),
                    null, live?.volumeSwipe != false, l2capConnected, "vol_swipe"
                )

                val swipeCat = makeCat("lp_sp_swipe", 40, loc("Volume Swipe Speed", "Wischtempo"))
                addRadioGroup(
                    swipeCat, "lp_sp_swipe_opt",
                    listOf(
                        loc("Default", "Standard") to null,
                        loc("Longer", "Länger") to null,
                        loc("Longest", "Am längsten") to null
                    ),
                    ((live?.swipeInterval ?: 1) - 1).coerceIn(0, 2),
                    l2capConnected
                ) { onControl("swipe_interval", it + 1) }

                val chimeCat = makeCat("lp_sp_chime", 50)
                val curChimeRaw = (live?.chimeVolume ?: CHIME_RAW_DEFAULT).coerceIn(CHIME_RAW_MIN, CHIME_RAW_MAX)
                sliderConfigs[KEY_CHIME_SLIDER] = PillSliderConfig(
                    value = curChimeRaw,
                    min = CHIME_RAW_MIN,
                    max = CHIME_RAW_MAX,
                    snap = CHIME_RAW_DEFAULT,
                    ticks = intArrayOf(20, 40, 60, 80, 100),
                    minLabel = "25%",
                    maxLabel = "125%",
                    formatValue = { "${rawToPercent(it)}%" },
                    enabled = l2capConnected,
                    onCommit = { raw -> onControl("chime_vol", raw) }
                )
                val chimePref = newPref(prefCls).apply {
                    setKey(this, KEY_CHIME_SLIDER)
                    setTitle(this, loc("Tone Volume", "Hinweiston-Lautstärke"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 1)
                }
                addPref(cl, chimeCat, chimePref)
            }
            "hearing_aid" -> {
                val cat = makeCat("lp_sp_ha", 10, loc("Hearing Aid", "Hörhilfe"))
                addSwitch(
                    cat, "lp_sp_ha_en", 1,
                    loc("Hearing Aid", "Hörhilfe"),
                    loc(
                        "Amplifies voices and surrounding sounds using your hearing profile.",
                        "Verstärkt Stimmen und Umgebungsgeräusche anhand deines Hörprofils."
                    ),
                    live?.hearingAidEnabled == true, l2capConnected, "hearing_aid"
                )
            }
            "equalizer" -> {
                eqBandValues = intArrayOf(live?.eqLow ?: 50, live?.eqMid ?: 50, live?.eqHigh ?: 50)
                eqCurveEnabled = l2capConnected

                val modeCat = makeCat("lp_sp_eq_mode", 10, loc("Mode", "Modus"))
                val eqEnabled = live?.eqEnabled == true
                val modePrefs = mutableListOf<Any>()
                listOf(
                    loc("Recommended", "Empfohlen"),
                    loc("Custom", "Benutzerdefiniert")
                ).forEachIndexed { idx, label ->
                    val p = newPref(markCls).apply {
                        setKey(this, "lp_sp_eq_m_$idx")
                        setTitle(this, label)
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setChecked(this, idx == (if (eqEnabled) 1 else 0))
                        setEnabled(this, l2capConnected)
                        setOrder(this, idx + 1)
                        setOnClick(this, cl) {
                            modePrefs.forEachIndexed { i, item -> setChecked(item, i == idx) }
                            onControl("eq_enabled", idx)
                        }
                    }
                    modePrefs.add(p)
                    addPref(cl, modeCat, p)
                }

                eqCurveCommit = { l, m, h ->
                    modePrefs.forEachIndexed { i, item -> setChecked(item, i == 1) }
                    val packed = ((l and 0xFF) shl 16) or ((m and 0xFF) shl 8) or (h and 0xFF)
                    onControl("eq_all", packed)
                }

                val curveCat = makeCat("lp_sp_eq_curve_cat", 15, loc("Equalizer", "Equalizer"))
                val curvePref = newPref(prefCls).apply {
                    setKey(this, KEY_EQ_CURVE)
                    setTitle(this, loc("Drag points to adjust Bass, Mid & Treble", "Punkte ziehen für Bass, Mitten & Höhen"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 1)
                }
                addPref(cl, curveCat, curvePref)

                val presetCat = makeCat("lp_sp_eq_presets", 20, loc("Presets", "Voreinstellungen"))
                val presetValues = listOf(
                    Triple(50, 50, 50),
                    Triple(80, 50, 45),
                    Triple(40, 75, 55),
                    Triple(45, 55, 80)
                )
                listOf(
                    loc("Flat", "Neutral"),
                    loc("Bass Boost", "Bass-Boost"),
                    loc("Vocal", "Stimme"),
                    loc("Treble", "Höhen")
                ).forEachIndexed { idx, label ->
                    val p = newPref(prefCls).apply {
                        setKey(this, "lp_sp_eq_p_$idx")
                        setTitle(this, label)
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setEnabled(this, l2capConnected)
                        setOrder(this, idx + 1)
                        setOnClick(this, cl) {
                            val (l, m, h) = presetValues[idx]
                            eqBandValues = intArrayOf(l, m, h)
                            eqCurveViewRef?.get()?.setBands(l, m, h)
                            modePrefs.forEachIndexed { i, item -> setChecked(item, i == 1) }
                            val packed = ((l and 0xFF) shl 16) or ((m and 0xFF) shl 8) or (h and 0xFF)
                            onControl("eq_all", packed)
                        }
                    }
                    addPref(cl, presetCat, p)
                }
            }
            "head_tracking" -> {
                registerLiveSubpageReceiver(ctx)
                if (l2capConnected) onControl("head_tracking", 1)

                val headCat = makeCat("lp_sp_head_3d_cat", 10, loc("Head Orientation", "Kopfausrichtung"))
                val headPref = newPref(prefCls).apply {
                    setKey(this, KEY_HEAD_3D)
                    setTitle(this, loc("Live 3D Head Tracking", "Live-3D-Kopf-Tracking"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 1)
                }
                addPref(cl, headCat, headPref)

                val gestCat = makeCat("lp_sp_hg", 20, loc("Head Gestures", "Kopfgesten"))
                addSwitch(
                    gestCat, "lp_sp_hg_en", 1,
                    loc("Head Gestures", "Kopfgesten"),
                    loc(
                        "Nod yes or shake no to answer or decline calls and announcements.",
                        "Nicke oder schüttle den Kopf, um auf Anrufe und Ansagen zu reagieren."
                    ),
                    live?.headGesturesEnabled == true, l2capConnected, "head_gestures"
                )
                val testPref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_hg_test")
                    setTitle(this, loc("Test Head Gestures", "Kopfgesten testen"))
                    setSummary(this, loc("Tap and nod or shake your head", "Tippen und nicken oder Kopf schütteln"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 2)
                    setOnClick(this, cl) {
                        setSummary(this, loc("Shake your head or nod…", "Schüttle deinen Kopf oder nicke…"))
                        onControl("test_head_gesture", 1)
                    }
                }
                gestureTestPrefRef = java.lang.ref.WeakReference(testPref)
                addPref(cl, gestCat, testPref)
                val htCat = makeCat("lp_sp_ht", 30, loc("Spatial Head Tracking", "Räumliches Kopf-Tracking"))
                addSwitch(
                    htCat, "lp_sp_ht_recenter_auto", 1,
                    loc("Automatically recenter after 5 seconds", "Nach 5 Sekunden automatisch zentrieren"),
                    loc(
                        "Gradually recenters your neutral head position when you hold still.",
                        "Zentriert die neutrale Kopfposition automatisch nach kurzem Stillhalten."
                    ),
                    live?.appleRecenter == true, l2capConnected, "apple_recenter"
                )
                addSwitch(
                    htCat, "lp_sp_ht_flip", 2,
                    loc("Flip Pitch / Roll", "Nick-/Rollachse umkehren"),
                    loc(
                        "Mirror orientation if left/right ear sensor is inverted.",
                        "Spiegelt die Ausrichtung, falls der Ohr-Sensor invertiert ist."
                    ),
                    live?.flipPitchRoll == true, l2capConnected, "flip_pitch_roll"
                )
            }
            "heart_rate" -> {
                val bpm = live?.heartRateBpm ?: 0
                if (bpm > 0 && hrHistory.lastOrNull() != bpm) hrHistory.add(bpm)
                val hrCat = makeCat("lp_sp_hr", 10, loc("Heart Rate", "Herzfrequenz"))
                val chartPref = newPref(prefCls).apply {
                    setKey(this, KEY_HR_CHART)
                    setTitle(this, loc("Live Heart Rate", "Live-Herzfrequenz"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 1)
                }
                addPref(cl, hrCat, chartPref)
                addSwitch(
                    hrCat, "lp_sp_hr_meas", 2,
                    loc("Measure Heart Rate", "Herzfrequenz messen"),
                    loc(
                        "Use the optical sensors in your AirPods to measure your heart rate.",
                        "Nutzt die optischen Sensoren deiner AirPods zur Herzfrequenzmessung."
                    ),
                    bpm > 0, l2capConnected, "hr_measure"
                )
                addSwitch(
                    hrCat, "lp_sp_hr_auto", 3,
                    loc("Start automatically", "Automatisch starten"),
                    loc(
                        "Automatically start heart rate measurement when wearing AirPods.",
                        "Startet die Herzfrequenzmessung automatisch beim Tragen der AirPods."
                    ),
                    live?.hrmAutoStart == true, true, "hrm_auto_start"
                )
                val workoutCat = makeCat("lp_sp_hr_workout_cat", 20, loc("Workout", "Workout"))
                val workoutPref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_hr_workout")
                    setTitle(this, loc("Workout", "Workout"))
                    setSummary(this, loc("Track live heart rate zones during a workout.", "Live-Herzfrequenzzonen während eines Workouts aufzeichnen."))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 1)
                    setOnClick(this, cl) { onOpenSubpage("workout") }
                }
                addPref(cl, workoutCat, workoutPref)
            }
            "workout" -> {
                val bpm = live?.heartRateBpm ?: 0
                if (bpm > 0 && hrHistory.lastOrNull() != bpm) hrHistory.add(bpm)
                val wChartCat = makeCat("lp_sp_w_chart_cat", 10, loc("Workout", "Workout"))
                val wChart = newPref(prefCls).apply {
                    setKey(this, KEY_HR_CHART)
                    setTitle(this, loc("Live Heart Rate", "Live-Herzfrequenz"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 1)
                }
                addPref(cl, wChartCat, wChart)

                val zonesCat = makeCat("lp_sp_w_zones_cat", 20, loc("Heart rate zones", "Herzfrequenzzonen"))
                val zonesPref = newPref(prefCls).apply {
                    setKey(this, KEY_WORKOUT_ZONES)
                    setTitle(this, loc("Zones", "Zonen"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 1)
                }
                addPref(cl, zonesCat, zonesPref)
                val wToggle = newPref(switchCls).apply {
                    setKey(this, "lp_sp_w_toggle")
                    setTitle(this, loc("Start workout", "Workout starten"))
                    setSummary(this, loc("Records live heart rate and time spent in each zone.", "Zeichnet Live-Herzfrequenz und Zeit pro Zone auf."))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setChecked(this, workoutRunning)
                    setEnabled(this, l2capConnected)
                    setOrder(this, 2)
                    setOnChange(this, cl) { v ->
                        workoutRunning = v
                        workoutZonesViewRef?.get()?.updateSamples(hrHistory.toList(), v)
                        onControl("workout_toggle", if (v) 1 else 0)
                        true
                    }
                }
                addPref(cl, zonesCat, wToggle)
            }
            "recordings" -> {
                registerLiveSubpageReceiver(ctx)
                recorderActive = live?.isRecording == true
                recorderL2capConnected = l2capConnected
                recorderToggleCallback = { want ->
                    if (!want || recorderL2capConnected) {
                        onControl("record_toggle", if (want) 1 else 0)
                    }
                }
                val recCat = makeCat("lp_sp_rec", 10, loc("Recorder", "Aufnahme"))
                val recPref = newPref(prefCls).apply {
                    setKey(this, KEY_RECORDER_CTRL)
                    setTitle(this, loc("AirPods Microphone Recorder", "AirPods-Mikrofon-Aufnahme"))
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setOrder(this, 1)
                }
                addPref(cl, recCat, recPref)

                val savedCat = makeCat("lp_sp_rec_saved", 20, loc("Saved Recordings", "Gespeicherte Aufnahmen"))
                fun fillSavedRecordings(listStr: String) {
                    runCatching {
                        val clear = findMethod(savedCat.javaClass, "removeAll")
                            ?: findMethod(savedCat.javaClass, "e1")
                        clear?.invoke(savedCat)
                    }
                    recordingNamesByIdx.clear()
                    val entries = listStr.lines().filter { it.isNotBlank() }
                    if (entries.isEmpty()) {
                        addInfoRow(savedCat, "lp_sp_rec_empty", 1, loc("No recordings yet", "Noch keine Aufnahmen"), "")
                    } else {
                        entries.forEachIndexed { idx, line ->
                            val parts = line.split("|")
                            val name = parts.getOrNull(0) ?: "Recording ${idx + 1}"
                            val date = parts.getOrNull(1) ?: ""
                            recordingNamesByIdx[idx] = name
                            val p = newPref(prefCls).apply {
                                setKey(this, "lp_sp_rec_item_$idx")
                                setTitle(this, name)
                                setSummary(
                                    this,
                                    if (date.isNotBlank()) "$date • ${loc("Tap to play • Hold for options", "Tippen: Abspielen • Halten: Optionen")}"
                                    else loc("Tap to play • Hold for options", "Tippen: Abspielen • Halten: Optionen")
                                )
                                setPersistent(this, false)
                                setIconSpaceReserved(this, false)
                                setOrder(this, idx + 1)
                                setOnClick(this, cl) { onControl("play_recording", idx) }
                            }
                            addPref(cl, savedCat, p)
                        }
                    }
                }
                fillSavedRecordings(live?.recordingsList.orEmpty())
                onRecordingListUpdated = { fresh ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        fillSavedRecordings(fresh)
                    }
                }
                onRecordingLongPress = { anchorView, idx, curName ->
                    val dialogCtx = anchorView.context
                    anchorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    fun handleAction(which: Int) {
                        when (which) {
                            0 -> {
                                val input = android.widget.EditText(dialogCtx).apply {
                                    setText(curName)
                                    setSelection(curName.length)
                                }
                                android.app.AlertDialog.Builder(dialogCtx)
                                    .setTitle(loc("Rename recording", "Aufnahme umbenennen"))
                                    .setView(input)
                                    .setPositiveButton(android.R.string.ok) { _, _ ->
                                        val newName = input.text.toString().trim()
                                        if (newName.isNotEmpty()) {
                                            onControlText("rename_recording", idx, newName)
                                        }
                                    }
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .show()
                            }
                            1 -> onControl("share_recording", idx)
                            2 -> onControl("delete_recording", idx)
                        }
                    }

                    // Use ColorOS 17's genuine native COUIPopupListWindow (com.coui.appcompat.poplist.b)
                    val shownNative = runCatching {
                        val loader = hostClassLoader ?: dialogCtx.classLoader
                        val popCls = loader.loadClass("com.coui.appcompat.poplist.b")
                        val itemCls = loader.loadClass("aa.rY")
                        val itemCtor = itemCls.getConstructor(
                            Drawable::class.java,
                            String::class.java,
                            java.lang.Boolean.TYPE
                        )
                        val iconEdit = dialogCtx.getDrawable(android.R.drawable.ic_menu_edit)
                        val iconShare = dialogCtx.getDrawable(android.R.drawable.ic_menu_share)
                        val iconDelete = dialogCtx.getDrawable(android.R.drawable.ic_menu_delete)
                        val items = arrayListOf(
                            itemCtor.newInstance(iconEdit, loc("Rename", "Umbenennen"), true),
                            itemCtor.newInstance(iconShare, loc("Share", "Teilen"), true),
                            itemCtor.newInstance(iconDelete, loc("Delete", "Löschen"), true)
                        )
                        val win = popCls.getConstructor(Context::class.java).newInstance(dialogCtx)
                        popCls.getDeclaredMethod("W0", List::class.java).invoke(win, items)
                        val dismissMethod = popCls.getMethod("dismiss")
                        val listener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                            runCatching { dismissMethod.invoke(win) }
                            handleAction(pos)
                        }
                        popCls.getDeclaredMethod(
                            "c1",
                            android.widget.AdapterView.OnItemClickListener::class.java
                        ).invoke(win, listener)
                        popCls.getDeclaredMethod("j1", View::class.java).invoke(win, anchorView)
                        // Attach ColorOS 17 genuine Contour Glow (COUISpotLightEffect) to the popup root view
                        runCatching {
                            val rootView = popCls.getDeclaredMethod("Z").invoke(win) as? View
                            if (rootView != null) {
                                val spotCls = loader.loadClass("com.coui.appcompat.spotlight.a")
                                val typeEnum = loader.loadClass(
                                    "com.coui.appcompat.spotlight.COUISpotLightEffect\$SpotLightType"
                                )
                                val winType = runCatching {
                                    typeEnum.getField("TYPE_TRANSPARENT_WINDOW_SMALL_1").get(null)
                                }.getOrElse {
                                    typeEnum.getField("TYPE_ROUNDRECT_1").get(null)
                                }
                                val spot = spotCls.getDeclaredConstructor().newInstance() as Drawable
                                spotCls.getDeclaredMethod("m", Context::class.java, typeEnum)
                                    .invoke(spot, dialogCtx, winType)
                                spotCls.getDeclaredMethod("g", java.lang.Boolean.TYPE).invoke(spot, true)
                                val rPx = 24f * dialogCtx.resources.displayMetrics.density
                                spotCls.getDeclaredMethod("h", java.lang.Float.TYPE).invoke(spot, rPx)
                                rootView.foreground = spot
                                spot.state = intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled)
                                runCatching { spotCls.getDeclaredMethod("e").invoke(spot) }
                            }
                        }
                        true
                    }.onFailure { Log.w(TAG, "Native COUIPopupListWindow unavailable", it) }.getOrDefault(false)

                    if (!shownNative) {
                        val d = dialogCtx.resources.displayMetrics.density
                        fun dp(v: Float) = (v * d).roundToInt()
                        val dark = (dialogCtx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                            Configuration.UI_MODE_NIGHT_YES
                        val container = LinearLayout(dialogCtx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                            background = android.graphics.drawable.GradientDrawable().apply {
                                cornerRadius = 24f * d
                                setColor(if (dark) Color.parseColor("#F01F2327") else Color.parseColor("#F5FFFFFF"))
                                setStroke(dp(1f), if (dark) Color.argb(48, 255, 255, 255) else Color.argb(28, 0, 0, 0))
                            }
                        }
                        val popup = android.widget.PopupWindow(container, dp(228f), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
                            isOutsideTouchable = true
                            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                        }
                        listOf(
                            loc("Rename", "Umbenennen"),
                            loc("Share", "Teilen"),
                            loc("Delete", "Löschen")
                        ).forEachIndexed { i, lbl ->
                            container.addView(TextView(dialogCtx).apply {
                                text = lbl
                                textSize = 15.5f
                                setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                                setTextColor(if (i == 2) Color.parseColor("#FF453A") else if (dark) Color.WHITE else Color.BLACK)
                                setOnClickListener { popup.dismiss(); handleAction(i) }
                            })
                        }
                        popup.showAsDropDown(anchorView, dp(24f), -anchorView.height / 2)
                    }
                }
            }
            "transparency" -> {
                val trMain = makeCat("lp_sp_tr_main", 10, loc("Custom Transparency Mode", "Eigener Transparenzmodus"))
                addSwitch(
                    trMain, "lp_sp_tr_en", 1,
                    loc("Custom Transparency Mode", "Eigener Transparenzmodus"),
                    loc(
                        "Customize amplification, balance, tone and ambient noise reduction.",
                        "Verstärkung, Balance, Klangfarbe und Umgebungsgeräuschreduzierung anpassen."
                    ),
                    live?.trEnabled == true, l2capConnected, "tr_enabled"
                )
                addSwitch(
                    trMain, "lp_sp_tr_boost", 2,
                    loc("Conversation Boost", "Konversationsverstärkung"),
                    loc(
                        "Focuses AirPods on the person talking in front of you.",
                        "Fokussiert die AirPods auf die Person vor dir."
                    ),
                    live?.trBoost == true, l2capConnected, "tr_boost"
                )

                val trSliders = makeCat("lp_sp_tr_sliders", 20, loc("Adjustments", "Anpassungen"))
                fun addTrSlider(
                    key: String,
                    order: Int,
                    title: String,
                    initial: Int,
                    min: Int,
                    max: Int,
                    snap: Int,
                    ticks: IntArray,
                    minLbl: String,
                    maxLbl: String,
                    fmt: (Int) -> String,
                    kind: String
                ) {
                    sliderConfigs[key] = PillSliderConfig(
                        value = initial.coerceIn(min, max),
                        min = min,
                        max = max,
                        snap = snap,
                        ticks = ticks,
                        minLabel = minLbl,
                        maxLabel = maxLbl,
                        formatValue = fmt,
                        enabled = l2capConnected,
                        onCommit = { v -> onControl(kind, v) }
                    )
                    val p = newPref(prefCls).apply {
                        setKey(this, key)
                        setTitle(this, title)
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setSelectable(this, false)
                        setEnabled(this, l2capConnected)
                        setOrder(this, order)
                    }
                    addPref(cl, trSliders, p)
                }
                addTrSlider(
                    "lp_sp_tr_amp", 1, loc("Amplification", "Verstärkung"),
                    live?.trAmp ?: 50, -100, 100, 0, intArrayOf(-100, -50, 0, 50, 100),
                    "-100%", "+100%", { if (it > 0) "+$it%" else "$it%" }, "tr_amp"
                )
                addTrSlider(
                    "lp_sp_tr_bal", 2, loc("Balance", "Balance"),
                    live?.trBal ?: 0, -100, 100, 0, intArrayOf(-100, 0, 100),
                    loc("Left", "Links"), loc("Right", "Rechts"),
                    { if (it == 0) loc("Center", "Mitte") else if (it < 0) "L ${-it}%" else "R $it%" }, "tr_bal"
                )
                addTrSlider(
                    "lp_sp_tr_tone", 3, loc("Tone", "Klangfarbe"),
                    live?.trTone ?: 0, -100, 100, 0, intArrayOf(-100, 0, 100),
                    loc("Darker", "Dunkler"), loc("Brighter", "Heller"),
                    { if (it > 0) "+$it%" else "$it%" }, "tr_tone"
                )
                addTrSlider(
                    "lp_sp_tr_anr", 4, loc("Ambient Noise Reduction", "Umgebungsgeräuschreduzierung"),
                    live?.trAnr ?: 0, 0, 100, 0, intArrayOf(0, 25, 50, 75, 100),
                    loc("Less", "Weniger"), loc("More", "Mehr"),
                    { "$it%" }, "tr_anr"
                )
            }
            "find_my" -> {
                registerLiveSubpageReceiver(ctx)
                // Pre-warm the Owner Case GATT link immediately when the Find My subpage opens.
                onControl("findmy_warm_up", 1)
                lastLiveAutoInfo = live?.findMyAutoInfo.orEmpty()
                val signedIn = (live?.findMySignedIn == true) && System.currentTimeMillis() > forcedSignedOutUntilMs
                lastFindMySignedIn = signedIn
                if (!signedIn) {
                    val loginCat = makeCat("lp_sp_fm_login", 10, "iCloud Find My")
                    val signInPref = newPref(prefCls).apply {
                        setKey(this, "lp_sp_fm_signin")
                        setTitle(this, "Sign in with iCloud")
                        setSummary(this, "Sign in with your Apple Account to locate your AirPods and recover Find My keys.")
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setOrder(this, 1)
                        setOnClick(this, cl) { onOpenFeature("find_my") }
                    }
                    addPref(cl, loginCat, signInPref)
                } else {
                    data class FmEntry(val label: String, val lat: Double?, val lon: Double?, val ts: Long?, val src: String)
                    val parsed = mutableListOf<FmEntry>()
                    runCatching {
                        val arr = org.json.JSONArray(live?.findMyItemsJson.orEmpty())
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            parsed.add(
                                FmEntry(
                                    label = o.optString("label", ""),
                                    lat = if (o.has("lat")) o.optDouble("lat") else null,
                                    lon = if (o.has("lon")) o.optDouble("lon") else null,
                                    ts = if (o.has("ts")) o.optLong("ts") else null,
                                    src = o.optString("src", "iCloud")
                                )
                            )
                        }
                    }
                    val firstPin = parsed.firstOrNull { it.lat != null && it.lon != null }
                    findMyHasPin = firstPin != null
                    if (firstPin != null) {
                        findMyPinLat = firstPin.lat!!
                        findMyPinLon = firstPin.lon!!
                    }

                    // 1. Native COUI Map card (tap to expand!)
                    val mapCat = makeCat("lp_sp_fm_map_cat", 10)
                    val mapPref = newPref(prefCls).apply {
                        setKey(this, KEY_FINDMY_MAP)
                        setTitle(this, "Location")
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setSelectable(this, false)
                        setOrder(this, 1)
                    }
                    addPref(cl, mapCat, mapPref)

                    // 2. Charging Case, Left AirPod, Right AirPod with real AirPods Pro 3 icons
                    val devCat = makeCat("lp_sp_fm_devs", 20, "Devices")
                    fun matchEntry(vararg needles: String): FmEntry? =
                        parsed.firstOrNull { e -> needles.any { e.label.lowercase(Locale.ROOT).contains(it) } }
                    val rows = listOf(
                        Triple("Charging Case", "case", matchEntry("case", "ladecase", "etui") ?: parsed.getOrNull(0)),
                        Triple("Left AirPod", "left", matchEntry("left", "links", "linker") ?: parsed.getOrNull(1)),
                        Triple("Right AirPod", "right", matchEntry("right", "rechts", "rechter") ?: parsed.getOrNull(2))
                    )
                    rows.forEachIndexed { idx, (title, iconKind, entry) ->
                        val summary = if (entry?.lat != null && entry.lon != null) {
                            val ageMin = if (entry.ts != null) ((System.currentTimeMillis() - entry.ts) / 60_000L).coerceAtLeast(0L) else 0L
                            val ageTxt = when {
                                ageMin < 1L -> "Just now"
                                ageMin < 60L -> "${ageMin}m ago"
                                else -> "${ageMin / 60}h ago"
                            }
                            val srcTag = if (entry.src.isNotBlank()) " · ${entry.src}" else ""
                            "$ageTxt$srcTag • ${String.format(Locale.US, "%.4f, %.4f", entry.lat, entry.lon)}"
                        } else {
                            "No location available yet"
                        }
                        val p = newPref(prefCls).apply {
                            setKey(this, "lp_sp_fm_dev_$idx")
                            setTitle(this, title)
                            setSummary(this, summary)
                            setPersistent(this, false)
                            loadAirPodsIcon(ctx, iconKind)?.let { dr ->
                                setIcon(this, dr)
                                setIconSpaceReserved(this, true)
                            } ?: setIconSpaceReserved(this, false)
                            setOrder(this, idx + 1)
                            setOnClick(this, cl) {
                                if (entry?.lat != null && entry.lon != null) {
                                    findMyPinLat = entry.lat
                                    findMyPinLon = entry.lon
                                    findMyHasPin = true
                                    findMyMapViewRef?.get()?.setLocation(entry.lat, entry.lon, true)
                                    val uri = android.net.Uri.parse("geo:${entry.lat},${entry.lon}?q=${entry.lat},${entry.lon}(${android.net.Uri.encode(title)})")
                                    runCatching {
                                        ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }
                                }
                            }
                        }
                        addPref(cl, devCat, p)
                        findMyDevPrefRefs[idx] = java.lang.ref.WeakReference(p)
                    }

                    // 2b. Native BLE Nearby Finding & Notify When Left Behind entries
                    val nearbyCat = makeCat("lp_sp_fm_nearby_cat", 25, "Nearby & Alerts")
                    val nearbyPref = newPref(prefCls).apply {
                        setKey(this, "lp_sp_fm_nearby")
                        setTitle(this, "Find Nearby")
                        setSummary(this, "Locate Charging Case, Left & Right AirPod via Bluetooth signal")
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setOrder(this, 1)
                        setOnClick(this, cl) {
                            nearbySelectedKey = "case"
                            onOpenSubpage("find_my_nearby")
                        }
                    }
                    addPref(cl, nearbyCat, nearbyPref)

                    val lbZoneCount = runCatching {
                        org.json.JSONArray(live?.leftBehindSafeZonesJson.orEmpty()).length()
                    }.getOrDefault(0)
                    val lbStatus = live?.leftBehindStatus?.takeIf { it.isNotBlank() }
                        ?: if (live?.leftBehindEnabled == true) "On" else "Off"
                    val lbSummary = if (live?.leftBehindEnabled == true && lbZoneCount > 0) {
                        "$lbStatus • $lbZoneCount Safe ${if (lbZoneCount == 1) "Zone" else "Zones"}"
                    } else {
                        lbStatus
                    }
                    val leftBehindPref = newPref(prefCls).apply {
                        setKey(this, "lp_sp_fm_left_behind")
                        setTitle(this, "Notify When Left Behind")
                        setSummary(this, lbSummary)
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setOrder(this, 2)
                        setOnClick(this, cl) {
                            onOpenSubpage("find_my_left_behind")
                        }
                    }
                    addPref(cl, nearbyCat, leftBehindPref)
                    findMyLeftBehindPrefRef = java.lang.ref.WeakReference(leftBehindPref)

                    // 3. Synchronization: button for Sync Now + switch for Auto Sync every 15 min
                    val syncCat = makeCat("lp_sp_fm_sync", 30, "Synchronization")
                    val syncNowPref = newPref(prefCls).apply {
                        setKey(this, "lp_sp_fm_sync_now")
                        setTitle(this, "Synchronize location now")
                        setSummary(this, "Fetch the latest Find My sighting immediately.")
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setOrder(this, 1)
                        setOnClick(this, cl) {
                            findMySyncRequestedAt = System.currentTimeMillis()
                            findMyInfoBeforeSync = lastLiveAutoInfo
                            setSummary(this, "Synchronizing…")
                            onControl("findmy_sync_now", 1)
                        }
                    }
                    findMySyncNowPrefRef = java.lang.ref.WeakReference(syncNowPref)
                    addPref(cl, syncCat, syncNowPref)
                    val autoPref = addSwitch(
                        syncCat, "lp_sp_fm_auto", 2,
                        "Synchronize automatically",
                        live?.findMyAutoInfo?.takeIf { it.isNotBlank() }?.let {
                            "Updates every 15 min • $it"
                        } ?: "Updates every 15 minutes in background.",
                        live?.findMyAutoSync == true, true, "findmy_auto_sync"
                    )
                    findMyAutoPrefRef = java.lang.ref.WeakReference(autoPref)

                    // 4. iCloud Account: Sign Out & Forget Keys
                    val accountCat = makeCat("lp_sp_fm_account", 40, "iCloud Account")
                    val signOutPref = newPref(prefCls).apply {
                        setKey(this, "lp_sp_fm_signout")
                        setTitle(this, "Sign Out of iCloud")
                        setSummary(this, "Forget stored Find My keys and sign out")
                        setPersistent(this, false)
                        setIconSpaceReserved(this, false)
                        setOrder(this, 1)
                        setOnClick(this, cl) {
                            onOpenSubpage("find_my_sign_out")
                        }
                    }
                    addPref(cl, accountCat, signOutPref)
                }
            }
            "find_my_sign_out" -> {
                registerLiveSubpageReceiver(ctx)
                val infoCat = makeCat("lp_sp_fm_so_info_cat", 10, "iCloud Account")
                val infoPref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_fm_so_info")
                    setTitle(this, "What happens when you sign out?")
                    setSummary(
                        this,
                        "Signing out removes your iCloud Find My session, forgets all stored BeaconStore keys and cached locations, and turns off background auto-refresh. You can sign back in anytime with your Apple Account and device passcode to recover your keys."
                    )
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setOrder(this, 1)
                }
                addPref(cl, infoCat, infoPref)

                val actCat = makeCat("lp_sp_fm_so_act_cat", 20, "Actions")
                val confirmTitle = android.text.SpannableString("Sign Out & Forget Keys").apply {
                    setSpan(
                        android.text.style.ForegroundColorSpan(0xFFE82A18.toInt()),
                        0,
                        length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                val confirmPref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_fm_so_confirm")
                    runCatching {
                        javaClass.getMethod("setTitle", CharSequence::class.java).invoke(this, confirmTitle)
                    }.onFailure {
                        setTitle(this, "Sign Out & Forget Keys")
                    }
                    setSummary(this, "Remove iCloud session and erase stored Find My keys")
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setOrder(this, 1)
                    setOnClick(this, cl) {
                        forcedSignedOutUntilMs = System.currentTimeMillis() + 6_000L
                        lastFindMySignedIn = false
                        onControl("findmy_sign_out", 1)
                        runCatching {
                            android.widget.Toast.makeText(
                                ctx.applicationContext,
                                "Signed out of iCloud. Stored Find My keys forgotten.",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                        onOpenSubpage("find_my")
                    }
                }
                addPref(cl, actCat, confirmPref)

                val cancelPref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_fm_so_cancel")
                    setTitle(this, "Cancel")
                    setSummary(this, "Keep your iCloud session and stored keys")
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setOrder(this, 2)
                    setOnClick(this, cl) {
                        onOpenSubpage("find_my")
                    }
                }
                addPref(cl, actCat, cancelPref)
            }
            "find_my_nearby" -> {
                registerLiveSubpageReceiver(ctx)
                nearbyTargetPrefRefs.clear()
                nearbySpeakerBtnRefs.clear()
                lastNearbySoundNotice = null
                nearbySoundControlCallback = { targetCode -> onControl("nearby_play_sound", targetCode) }
                onControl("nearby_start", 1)

                // 1. Live ColorOS 17 Radar card (dBm readout, no percentages)
                val radarCat = makeCat("lp_sp_nb_radar_cat", 10)
                val radarPref = newPref(prefCls).apply {
                    setKey(this, KEY_FINDMY_NEARBY_RADAR)
                    setTitle(this, "Signal Radar")
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setOrder(this, 1)
                }
                addPref(cl, radarCat, radarPref)

                val statusPref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_nb_status")
                    setTitle(this, "Scanner Status")
                    setSummary(this, "Starting BLE scan…")
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setOrder(this, 2)
                }
                nearbyStatusPrefRef = java.lang.ref.WeakReference(statusPref)
                addPref(cl, radarCat, statusPref)

                // 2. Charging Case, Left AirPod, Right AirPod selector cards
                val devCat = makeCat("lp_sp_nb_devs", 20, "Device Components")
                val items = listOf(
                    Triple("case", "Charging Case", "case"),
                    Triple("left", "Left AirPod", "left"),
                    Triple("right", "Right AirPod", "right")
                )
                items.forEachIndexed { idx, (keyId, title, iconKind) ->
                    val p = newPref(prefCls).apply {
                        setKey(this, "lp_sp_nb_dev_$keyId")
                        setTitle(this, if (nearbySelectedKey == keyId) "● $title" else title)
                        setSummary(this, "Waiting for BLE signal…")
                        setPersistent(this, false)
                        loadAirPodsIcon(ctx, iconKind)?.let { dr ->
                            setIcon(this, dr)
                            setIconSpaceReserved(this, true)
                        } ?: setIconSpaceReserved(this, false)
                        setOrder(this, idx + 1)
                        setOnClick(this, cl) {
                            nearbySelectedKey = keyId
                            lastNearbyJson?.let { updateNearbyUi(it) }
                        }
                    }
                    addPref(cl, devCat, p)
                    nearbyTargetPrefRefs[keyId] = java.lang.ref.WeakReference(p)
                }
            }
            "find_my_left_behind" -> {
                registerLiveSubpageReceiver(ctx)
                val mac = live?.macAddress.orEmpty()

                val mainCat = makeCat("lp_sp_lb_main", 10, "Notify When Left Behind")
                val lbSwitch = addSwitch(
                    mainCat, "lp_sp_lb_enable", 1,
                    "Notify When Left Behind",
                    live?.leftBehindStatus?.takeIf { it.isNotBlank() && live.leftBehindEnabled }
                        ?: "Alert when you leave your Charging Case or AirPods behind.",
                    live?.leftBehindEnabled == true, true, "leftbehind_enabled"
                )
                lbSwitchPrefRef = java.lang.ref.WeakReference(lbSwitch)

                val initialRadius = (live?.leftBehindRadiusMeters ?: 135).coerceIn(120, 150)
                sliderConfigs["lp_sp_lb_radius"] = PillSliderConfig(
                    value = initialRadius,
                    min = 120,
                    max = 150,
                    snap = 135,
                    ticks = intArrayOf(120, 135, 150),
                    minLabel = "120 m",
                    maxLabel = "150 m",
                    formatValue = { "$it m" },
                    enabled = true,
                    onCommit = { v -> onControl("leftbehind_radius", v) }
                )
                val radPref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_lb_radius")
                    setTitle(this, "Alert Distance")
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setSelectable(this, false)
                    setEnabled(this, true)
                    setOrder(this, 2)
                }
                addPref(cl, mainCat, radPref)

                val zonesCat = makeCat("lp_sp_lb_zones", 20, "Safe Zones")
                lbZonesCatRef = java.lang.ref.WeakReference(zonesCat)
                val dynamicZonePrefs = mutableListOf<Any>()

                fun sendZoneBroadcast(kind: String, value: Int, zoneId: String? = null, name: String? = null, wifi: Int? = null) {
                    runCatching {
                        val intent = android.content.Intent(ACTION_COLOROS_CONTROL)
                            .setPackage("me.kavishdevar.librepods")
                            .putExtra("mac", mac)
                            .putExtra("kind", kind)
                            .putExtra("value", value)
                        if (zoneId != null) intent.putExtra("zone_id", zoneId)
                        if (name != null) intent.putExtra("name", name)
                        if (wifi != null) intent.putExtra("wifi", wifi)
                        ctx.sendColorOsControl(intent)
                    }
                }

                val addZonePref = newPref(prefCls).apply {
                    setKey(this, "lp_sp_lb_add_zone")
                    setTitle(this, "Add current location")
                    setSummary(this, "Suppress left-behind alerts at this place or Wi-Fi network")
                    setPersistent(this, false)
                    setIconSpaceReserved(this, false)
                    setOrder(this, 1)
                    setOnClick(this, cl) {
                        val density = ctx.resources.displayMetrics.density
                        val pad = (20 * density).toInt()
                        val container = android.widget.LinearLayout(ctx).apply {
                            orientation = android.widget.LinearLayout.VERTICAL
                            setPadding(pad, (12 * density).toInt(), pad, 0)
                        }
                        val nameInput = android.widget.EditText(ctx).apply {
                            setText("Home")
                            hint = "Safe Zone name"
                            setSingleLine(true)
                        }
                        val radiusLabel = android.widget.TextView(ctx).apply {
                            text = "Radius: 150 m"
                            setPadding(0, (12 * density).toInt(), 0, (4 * density).toInt())
                        }
                        var pickedRadius = 150
                        val seek = android.widget.SeekBar(ctx).apply {
                            max = 9 // 50..500 in 50m steps
                            progress = 2 // 150m
                            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                                    pickedRadius = 50 + p * 50
                                    radiusLabel.text = "Radius: $pickedRadius m"
                                }
                                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
                            })
                        }
                        val wifiCheck = android.widget.CheckBox(ctx).apply {
                            text = "Include current Wi-Fi"
                            isChecked = true
                        }
                        container.addView(nameInput)
                        container.addView(radiusLabel)
                        container.addView(seek)
                        container.addView(wifiCheck)
                        fun showNativeCouiDialog(
                            title: String,
                            view: View,
                            positiveLabel: String,
                            onPositive: () -> Unit,
                            neutralLabel: String? = null,
                            onNeutral: (() -> Unit)? = null
                        ) {
                            val built = runCatching {
                                val couiBuilderCls = cl.loadClass("com.coui.appcompat.dialog.COUIAlertDialogBuilder")
                                val b = couiBuilderCls.getConstructor(Context::class.java).newInstance(ctx)
                                couiBuilderCls.getMethod("setTitle", CharSequence::class.java).invoke(b, title)
                                couiBuilderCls.getMethod("setView", View::class.java).invoke(b, view)
                                couiBuilderCls.getMethod(
                                    "setNegativeButton",
                                    Int::class.javaPrimitiveType,
                                    android.content.DialogInterface.OnClickListener::class.java
                                ).invoke(b, android.R.string.cancel, null)
                                couiBuilderCls.getMethod(
                                    "setPositiveButton",
                                    CharSequence::class.java,
                                    android.content.DialogInterface.OnClickListener::class.java
                                ).invoke(b, positiveLabel, android.content.DialogInterface.OnClickListener { _, _ -> onPositive() })
                                if (neutralLabel != null && onNeutral != null) {
                                    couiBuilderCls.getMethod(
                                        "setNeutralButton",
                                        CharSequence::class.java,
                                        android.content.DialogInterface.OnClickListener::class.java
                                    ).invoke(b, neutralLabel, android.content.DialogInterface.OnClickListener { _, _ -> onNeutral() })
                                }
                                couiBuilderCls.getMethod("show").invoke(b)
                            }.isSuccess
                            if (!built) {
                                android.app.AlertDialog.Builder(ctx)
                                    .setTitle(title)
                                    .setView(view)
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setPositiveButton(positiveLabel) { _, _ -> onPositive() }
                                    .apply {
                                        if (neutralLabel != null && onNeutral != null) {
                                            setNeutralButton(neutralLabel) { _, _ -> onNeutral() }
                                        }
                                    }
                                    .show()
                            }
                        }
                        showNativeCouiDialog(
                            title = "Add Safe Zone",
                            view = container,
                            positiveLabel = "Save",
                            onPositive = {
                                val nm = nameInput.text?.toString()?.trim().orEmpty().ifBlank { "Safe Zone" }
                                sendZoneBroadcast(
                                    kind = "leftbehind_add_safe_zone",
                                    value = pickedRadius,
                                    name = nm,
                                    wifi = if (wifiCheck.isChecked) 1 else 0
                                )
                            }
                        )
                    }
                }
                addPref(cl, zonesCat, addZonePref)

                fun populateZoneRows(zonesJson: String) {
                    val cat = lbZonesCatRef?.get() ?: return
                    val remMethod = findMethod(cat.javaClass, "removePreference", cl.loadClass("androidx.preference.Preference"))
                    dynamicZonePrefs.forEach { old -> runCatching { remMethod?.invoke(cat, old) } }
                    dynamicZonePrefs.clear()

                    val arr = runCatching { org.json.JSONArray(zonesJson) }.getOrNull()
                    if (arr == null || arr.length() == 0) {
                        val emptyPref = newPref(prefCls).apply {
                            setKey(this, "lp_sp_lb_zone_empty")
                            setTitle(this, "No Safe Zones")
                            setSummary(this, "Add places like Home or Work to avoid alerts there.")
                            setPersistent(this, false)
                            setIconSpaceReserved(this, false)
                            setSelectable(this, false)
                            setOrder(this, 10)
                        }
                        addPref(cl, cat, emptyPref)
                        dynamicZonePrefs.add(emptyPref)
                        return
                    }

                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id")
                        val name = o.optString("name", "Safe Zone")
                        val radius = o.optInt("radius", 150)
                        val wifi = o.optString("wifi", "")
                        val summary = buildString {
                            append("$radius m radius")
                            if (wifi.isNotBlank()) append(" • Wi-Fi: $wifi")
                        }
                        val zPref = newPref(prefCls).apply {
                            setKey(this, "lp_sp_lb_zone_$i")
                            setTitle(this, name)
                            setSummary(this, summary)
                            setPersistent(this, false)
                            setIconSpaceReserved(this, false)
                            setOrder(this, 10 + i)
                            setOnClick(this, cl) {
                                val density = ctx.resources.displayMetrics.density
                                val pad = (20 * density).toInt()
                                val container = android.widget.LinearLayout(ctx).apply {
                                    orientation = android.widget.LinearLayout.VERTICAL
                                    setPadding(pad, (12 * density).toInt(), pad, 0)
                                }
                                var editedRadius = radius.coerceIn(50, 500)
                                val radLbl = android.widget.TextView(ctx).apply {
                                    text = "Radius: $editedRadius m"
                                }
                                val seek = android.widget.SeekBar(ctx).apply {
                                    max = 9
                                    progress = ((editedRadius - 50) / 50).coerceIn(0, 9)
                                    setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                                        override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                                            editedRadius = 50 + p * 50
                                            radLbl.text = "Radius: $editedRadius m"
                                        }
                                        override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                                        override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
                                    })
                                }
                                container.addView(radLbl)
                                container.addView(seek)
                                val couiBuilt = runCatching {
                                    val couiBuilderCls = cl.loadClass("com.coui.appcompat.dialog.COUIAlertDialogBuilder")
                                    val b = couiBuilderCls.getConstructor(Context::class.java).newInstance(ctx)
                                    couiBuilderCls.getMethod("setTitle", CharSequence::class.java).invoke(b, name)
                                    couiBuilderCls.getMethod("setView", View::class.java).invoke(b, container)
                                    couiBuilderCls.getMethod(
                                        "setNeutralButton",
                                        CharSequence::class.java,
                                        android.content.DialogInterface.OnClickListener::class.java
                                    ).invoke(b, "Remove", android.content.DialogInterface.OnClickListener { _, _ ->
                                        sendZoneBroadcast("leftbehind_delete_safe_zone", 0, zoneId = id)
                                    })
                                    couiBuilderCls.getMethod(
                                        "setNegativeButton",
                                        Int::class.javaPrimitiveType,
                                        android.content.DialogInterface.OnClickListener::class.java
                                    ).invoke(b, android.R.string.cancel, null)
                                    couiBuilderCls.getMethod(
                                        "setPositiveButton",
                                        CharSequence::class.java,
                                        android.content.DialogInterface.OnClickListener::class.java
                                    ).invoke(b, "Save", android.content.DialogInterface.OnClickListener { _, _ ->
                                        sendZoneBroadcast("leftbehind_update_safe_zone", editedRadius, zoneId = id)
                                    })
                                    couiBuilderCls.getMethod("show").invoke(b)
                                }.isSuccess
                                if (!couiBuilt) {
                                    android.app.AlertDialog.Builder(ctx)
                                        .setTitle(name)
                                        .setView(container)
                                        .setNeutralButton("Remove") { _, _ ->
                                            sendZoneBroadcast("leftbehind_delete_safe_zone", 0, zoneId = id)
                                        }
                                        .setNegativeButton(android.R.string.cancel, null)
                                        .setPositiveButton("Save") { _, _ ->
                                            sendZoneBroadcast("leftbehind_update_safe_zone", editedRadius, zoneId = id)
                                        }
                                        .show()
                                }
                            }
                        }
                        addPref(cl, cat, zPref)
                        dynamicZonePrefs.add(zPref)
                    }
                }

                val initialZones = live?.leftBehindSafeZonesJson.orEmpty()
                lbLastZonesJson = initialZones
                lbZonesRefreshFn = ::populateZoneRows
                populateZoneRows(initialZones)
            }
            "hearing_protection" -> {
                val cat = makeCat("lp_sp_hp", 10)
                addSwitch(
                    cat, "lp_sp_loud", 1,
                    loc("Loud Sound Reduction", "Reduzierung lauter Töne"),
                    loc("Reduces exposure to loud environmental sounds.", "Reduziert laute Umgebungsgeräusche."),
                    live?.loudSoundReduction == true, l2capConnected, "loud_sound"
                )
                addSwitch(
                    cat, "lp_sp_ppe", 2,
                    loc("Work / PPE Mode", "Arbeits- / PPE-Modus"),
                    null, live?.ppeEnabled == true, l2capConnected, "ppe"
                )
            }
            "version_info" -> {
                val cat = makeCat("lp_sp_info", 10, loc("Device", "Gerät"))
                addInfoRow(cat, "lp_sp_name", 1, loc("Device Name", "Gerätename"), live?.deviceName.orEmpty().ifBlank { "AirPods" })
                if (!live?.modelNumber.isNullOrBlank()) {
                    addInfoRow(cat, "lp_sp_model", 2, loc("Model Number", "Modellnummer"), live!!.modelNumber)
                }
                if (!live?.firmwareVersion.isNullOrBlank()) {
                    addInfoRow(cat, "lp_sp_fw", 3, loc("Firmware", "Firmware"), live!!.firmwareVersion)
                }
                if (!live?.macAddress.isNullOrBlank()) {
                    addInfoRow(cat, "lp_sp_mac", 4, loc("MAC Address", "MAC-Adresse"), live!!.macAddress)
                }
            }
        }

        Log.i(TAG, "Opened 100% native COUI PreferenceScreen subpage: $subpage (l2cap=$l2capConnected)")
        return createdCats
    }

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var cur: Class<*>? = cls
        while (cur != null) {
            runCatching { return cur.getDeclaredMethod(name, *params).apply { isAccessible = true } }
            cur = cur.superclass
        }
        return null
    }

    private fun addPref(cl: ClassLoader, group: Any, pref: Any) {
        val base = runCatching { cl.loadClass("androidx.preference.Preference") }.getOrNull() ?: return
        val m = findMethod(group.javaClass, "addPreference", base)
            ?: findMethod(group.javaClass, "W0", base)
        m?.invoke(group, pref)
    }

    private fun setKey(pref: Any, key: String) {
        val m = findMethod(pref.javaClass, "setKey", String::class.java)
            ?: findMethod(pref.javaClass, "D0", String::class.java)
        m?.invoke(pref, key)
    }

    private fun setTitle(pref: Any, title: CharSequence) {
        val m = findMethod(pref.javaClass, "setTitle", CharSequence::class.java)
            ?: findMethod(pref.javaClass, "O0", CharSequence::class.java)
        m?.invoke(pref, title)
    }

    private fun setSummary(pref: Any, summary: CharSequence) {
        val m = findMethod(pref.javaClass, "setSummary", CharSequence::class.java)
            ?: findMethod(pref.javaClass, "L0", CharSequence::class.java)
        m?.invoke(pref, summary)
    }

    private fun setOrder(pref: Any, order: Int) {
        val m = findMethod(pref.javaClass, "setOrder", java.lang.Integer.TYPE)
            ?: findMethod(pref.javaClass, "I0", java.lang.Integer.TYPE)
        m?.invoke(pref, order)
    }

    private fun setPersistent(pref: Any, persistent: Boolean) {
        val m = findMethod(pref.javaClass, "setPersistent", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "J0", java.lang.Boolean.TYPE)
        m?.invoke(pref, persistent)
    }

    private fun setIconSpaceReserved(pref: Any, reserved: Boolean) {
        val m = findMethod(pref.javaClass, "setIconSpaceReserved", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "B0", java.lang.Boolean.TYPE)
        m?.invoke(pref, reserved)
    }

    private fun setIcon(pref: Any, icon: Drawable) {
        val m = findMethod(pref.javaClass, "setIcon", Drawable::class.java)
            ?: findMethod(pref.javaClass, "A0", Drawable::class.java)
        m?.invoke(pref, icon)
    }

    private fun setEnabled(pref: Any, enabled: Boolean) {
        val m = findMethod(pref.javaClass, "setEnabled", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "x0", java.lang.Boolean.TYPE)
        m?.invoke(pref, enabled)
    }

    private fun setSelectable(pref: Any, selectable: Boolean) {
        val m = findMethod(pref.javaClass, "setSelectable", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "K0", java.lang.Boolean.TYPE)
        m?.invoke(pref, selectable)
    }

    private fun setChecked(pref: Any, checked: Boolean) {
        val m = findMethod(pref.javaClass, "setChecked", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "W0", java.lang.Boolean.TYPE)
        m?.invoke(pref, checked)
    }

    private fun setOnClick(pref: Any, cl: ClassLoader, action: () -> Unit) {
        runCatching {
            val setter = findByName(pref.javaClass, "setOnPreferenceClickListener")
                ?: findByName(pref.javaClass, "H0")
                ?: return@runCatching
            val iface = setter.parameterTypes.singleOrNull() ?: return@runCatching
            val proxy = Proxy.newProxyInstance(cl, arrayOf(iface)) { _, method, _ ->
                if (method.returnType == java.lang.Boolean.TYPE) {
                    action()
                    true
                } else false
            }
            setter.invoke(pref, proxy)
        }.onFailure { Log.w(TAG, "setOnClick failed", it) }
    }

    private fun setOnChange(pref: Any, cl: ClassLoader, action: (Boolean) -> Boolean) {
        runCatching {
            val setter = findByName(pref.javaClass, "setOnPreferenceChangeListener")
                ?: findByName(pref.javaClass, "G0")
                ?: return@runCatching
            val iface = setter.parameterTypes.singleOrNull() ?: return@runCatching
            val proxy = Proxy.newProxyInstance(cl, arrayOf(iface)) { _, method, args ->
                if (method.returnType == java.lang.Boolean.TYPE && args != null && args.size >= 2) {
                    val value = args[1] as? Boolean ?: return@newProxyInstance false
                    action(value)
                } else false
            }
            setter.invoke(pref, proxy)
        }.onFailure { Log.w(TAG, "setOnChange failed", it) }
    }

    private fun setVisible(pref: Any, visible: Boolean) {
        val m = findMethod(pref.javaClass, "setVisible", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "P0", java.lang.Boolean.TYPE)
        m?.invoke(pref, visible)
    }

    private fun updateNearbyUi(root: org.json.JSONObject) {
        val scanning = root.optBoolean("scanning", false)
        val btOn = root.optBoolean("btOn", true)
        val hasPerm = root.optBoolean("hasPerm", true)
        val hasKeys = root.optBoolean("hasKeys", false)
        val macCount = root.optInt("macCount", 0)
        val err = root.optString("err", "")
        val records = root.optString("records", "")
        val unmatched = root.optString("unmatched", "")
        val devName = root.optString("devName", "").ifBlank { "no device" }
        val devConn = root.optBoolean("devConn", false)
        val targets = root.optJSONObject("targets")

        val soundObj = root.optJSONObject("sound")
        val soundMsg = soundObj?.optString("msg", "").orEmpty()
        val soundIsErr = soundObj?.optBoolean("isErr", false) == true

        nearbyStatusPrefRef?.get()?.let { sp ->
            val msg = when {
                !btOn -> "Bluetooth is off. Turn on Bluetooth to search nearby."
                !hasPerm -> "Bluetooth scan permission missing in LibrePods."
                soundMsg.isNotBlank() -> soundMsg
                err.isNotBlank() -> err
                !hasKeys -> "No BeaconStore keys imported yet · scanning fallback"
                scanning -> "BLE scan active · $macCount target MACs"
                else -> "Scan paused"
            }
            setSummary(sp, msg)
        }
        if (soundMsg.isNotBlank() && soundIsErr && soundMsg != lastNearbySoundNotice) {
            lastNearbySoundNotice = soundMsg
            liveReceiverCtx?.get()?.let { appCtx ->
                android.widget.Toast.makeText(appCtx, soundMsg, android.widget.Toast.LENGTH_SHORT).show()
            }
        } else if (soundMsg.isBlank()) {
            lastNearbySoundNotice = null
        }

        for (k in listOf("case", "left", "right")) {
            nearbySpeakerBtnRefs[k]?.get()?.let { btn ->
                applyNearbySpeakerState(k, btn, soundObj)
            }
        }

        val labels = mapOf(
            "case" to "Charging Case",
            "left" to "Left AirPod",
            "right" to "Right AirPod"
        )
        for ((keyId, baseTitle) in labels) {
            val t = targets?.optJSONObject(keyId)
            val pref = nearbyTargetPrefRefs[keyId]?.get() ?: continue
            val selected = nearbySelectedKey == keyId
            val out = t?.optBoolean("out", false) == true
            val titlePrefix = if (selected) "● " else ""
            val titleSuffix = if (out) "  [Out of case]" else ""
            setTitle(pref, "$titlePrefix$baseTitle$titleSuffix")

            val level = t?.optDouble("level", 0.0)?.toFloat() ?: 0f
            val hasSmooth = t != null && t.has("smooth")
            val smooth = if (hasSmooth) t!!.optDouble("smooth").toFloat() else null
            val proxLabel = t?.optString("proxLabel", "No signal") ?: "No signal"
            val hasAge = t != null && t.has("age")
            val ageSec = if (hasAge) t!!.optLong("age") / 1000f else null
            val hasKey = t?.optBoolean("hasKey", false) == true

            val summary = if (level > 0f && smooth != null) {
                val ageTxt = ageSec?.let { String.format(Locale.US, " · %.1fs ago", it) } ?: ""
                String.format(Locale.US, "%.0f dBm · %s%s", smooth, proxLabel, ageTxt)
            } else if (hasAge && ageSec != null) {
                "$proxLabel · ${String.format(Locale.US, "%.0fs ago", ageSec)}"
            } else {
                if (hasKey) "$proxLabel · Key ready" else "$proxLabel · No key"
            }
            setSummary(pref, summary)
        }

        val focused = targets?.optJSONObject(nearbySelectedKey)
        nearbyRadarViewRef?.get()?.updateState(
            targetTitle = labels[nearbySelectedKey] ?: "Charging Case",
            proximityCode = focused?.optString("prox", "NO_SIGNAL") ?: "NO_SIGNAL",
            proximityLabel = focused?.optString("proxLabel", "No signal") ?: "No signal",
            signalLevel = focused?.optDouble("level", 0.0)?.toFloat() ?: 0f,
            smoothedRssi = if (focused != null && focused.has("smooth")) focused.optDouble("smooth").toFloat() else null,
            isStale = focused?.optBoolean("stale", false) == true,
            isOutOfCase = focused?.optBoolean("out", false) == true,
            isScanning = scanning
        )

        nearbyDebugPrefRef?.get()?.let { dp ->
            val src = focused?.optString("src", "None") ?: "None"
            val mac = focused?.optString("mac", "").orEmpty().ifBlank { "–" }
            val ratchet = focused?.optString("ratchet", "").orEmpty().ifBlank { "–" }
            val rawStr = if (focused != null && focused.has("raw")) "${focused.optInt("raw")} dBm" else "–"
            val smStr = if (focused != null && focused.has("smooth")) {
                String.format(Locale.US, "%.1f dBm", focused.optDouble("smooth"))
            } else "–"
            val ageStr = if (focused != null && focused.has("age")) {
                String.format(Locale.US, "%.1fs (%d pkts)", focused.optLong("age") / 1000f, focused.optInt("pkts", 0))
            } else "none"
            val lines = buildString {
                append("Source: ").append(src).append('\n')
                append("MAC: ").append(mac).append('\n')
                append("Ratchet: ").append(ratchet).append('\n')
                append("RSSI (Raw / Smooth): ").append(rawStr).append(" / ").append(smStr).append('\n')
                append("Last packet: ").append(ageStr).append('\n')
                append("Device: ").append(devName).append(if (devConn) " (connected)" else " (disconnected)")
                if (records.isNotBlank()) append("\nRecords: ").append(records)
                if (unmatched.isNotBlank()) append("\nUnmatched 0xFCB2: ").append(unmatched)
            }
            setSummary(dp, lines)
        }
    }

    private fun applyNearbySpeakerState(
        keyId: String,
        btn: ColorOsSpeakerActionView,
        soundObj: org.json.JSONObject?
    ) {
        val playing = when (keyId) {
            "case" -> soundObj?.optBoolean("casePlaying", false) == true
            "left" -> soundObj?.optBoolean("leftPlaying", false) == true
            else -> soundObj?.optBoolean("rightPlaying", false) == true
        }
        val busy = keyId == "case" && soundObj?.optBoolean("caseBusy", false) == true
        val dimmed = when (keyId) {
            "left" -> soundObj?.optBoolean("leftBlocked", false) == true
            "right" -> soundObj?.optBoolean("rightBlocked", false) == true
            else -> false
        }
        btn.updateVisual(playing = playing, busy = busy, dimmed = dimmed)
    }

    /**
     * Compact circular COUI 17 Speaker / Busy / Stop button placed in the right slot
     * of each Device Components row in native Find Nearby.
     */
    private class ColorOsSpeakerActionView(context: Context) : View(context) {
        private var playing = false
        private var busy = false
        private var dimmed = false
        private var spinAngle = 0f
        private var spinAnimator: android.animation.ValueAnimator? = null

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val speakerPath = Path()
        private val arcRect = RectF()

        fun updateVisual(playing: Boolean, busy: Boolean, dimmed: Boolean) {
            if (this.playing == playing && this.busy == busy && this.dimmed == dimmed) return
            this.playing = playing
            this.busy = busy
            this.dimmed = dimmed
            if (busy && !playing) {
                startSpin()
            } else {
                stopSpin()
            }
            invalidate()
        }

        private fun startSpin() {
            if (spinAnimator?.isRunning == true) return
            spinAnimator = android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 900L
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    spinAngle = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun stopSpin() {
            spinAnimator?.cancel()
            spinAnimator = null
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            stopSpin()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val cx = width / 2f
            val cy = height / 2f
            val r = kotlin.math.min(width, height) / 2f - 1f * d
            val isNight = (resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES

            bgPaint.color = when {
                playing -> Color.argb(42, 235, 68, 56)
                busy -> Color.argb(42, 46, 125, 255)
                isNight -> Color.argb(32, 255, 255, 255)
                else -> Color.argb(20, 0, 0, 0)
            }
            canvas.drawCircle(cx, cy, r, bgPaint)

            if (busy && !playing) {
                val sr = 8f * d
                arcRect.set(cx - sr, cy - sr, cx + sr, cy + sr)
                strokePaint.strokeWidth = 2.1f * d
                strokePaint.color = Color.argb(65, 46, 125, 255)
                canvas.drawArc(arcRect, 0f, 360f, false, strokePaint)
                strokePaint.color = Color.rgb(46, 125, 255)
                canvas.drawArc(arcRect, spinAngle, 110f, false, strokePaint)
                return
            }

            if (playing) {
                val hs = 5.5f * d
                strokePaint.strokeWidth = 2.2f * d
                strokePaint.color = Color.rgb(235, 68, 56)
                canvas.drawLine(cx - hs, cy - hs, cx + hs, cy + hs, strokePaint)
                canvas.drawLine(cx + hs, cy - hs, cx - hs, cy + hs, strokePaint)
                return
            }

            val fg = if (isNight) {
                if (dimmed) Color.argb(115, 255, 255, 255) else Color.argb(235, 255, 255, 255)
            } else {
                if (dimmed) Color.argb(105, 0, 0, 0) else Color.argb(225, 0, 0, 0)
            }
            iconPaint.color = fg
            strokePaint.color = fg
            strokePaint.strokeWidth = 1.6f * d

            // Speaker body shifted slightly left to leave room for 2 sound arcs
            val sx = cx - 2.2f * d
            speakerPath.reset()
            speakerPath.moveTo(sx - 6.2f * d, cy - 2.6f * d)
            speakerPath.lineTo(sx - 2.6f * d, cy - 2.6f * d)
            speakerPath.lineTo(sx + 1.8f * d, cy - 6.2f * d)
            speakerPath.lineTo(sx + 1.8f * d, cy + 6.2f * d)
            speakerPath.lineTo(sx - 2.6f * d, cy + 2.6f * d)
            speakerPath.lineTo(sx - 6.2f * d, cy + 2.6f * d)
            speakerPath.close()
            canvas.drawPath(speakerPath, iconPaint)

            // Inner sound wave arc
            val r1 = 3.8f * d
            arcRect.set(sx + 1.5f * d - r1, cy - r1, sx + 1.5f * d + r1, cy + r1)
            canvas.drawArc(arcRect, -42f, 84f, false, strokePaint)
            // Outer sound wave arc
            val r2 = 6.8f * d
            arcRect.set(sx + 1.5f * d - r2, cy - r2, sx + 1.5f * d + r2, cy + r2)
            canvas.drawArc(arcRect, -48f, 96f, false, strokePaint)
        }
    }

    /**
     * Native ColorOS 17 BLE Nearby Radar View embedded inside a COUI Preference card.
     * Displays live smoothed dBm (no percentages), concentric pulse waves, arc gauge, and proximity label.
     */
    private class ColorOsNearbyRadarView(context: Context) : View(context) {
        private var targetTitle = "Charging Case"
        private var proximityCode = "NO_SIGNAL"
        private var proximityLabel = "No signal"
        private var targetLevel = 0f
        private var displayLevel = 0f
        private var smoothedRssi: Float? = null
        private var isStale = false
        private var isOutOfCase = false
        private var isScanning = false
        private var pulsePhase = 0f
        private var lastFrameMs = 0L

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val bigTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private val animRunnable = object : Runnable {
            override fun run() {
                if (!isAttachedToWindow) return
                val now = android.os.SystemClock.uptimeMillis()
                val dt = if (lastFrameMs > 0L) ((now - lastFrameMs).coerceIn(1L, 80L) / 1000f) else 0.016f
                lastFrameMs = now
                val cycleSec = when (proximityCode) {
                    "IMMEDIATE" -> 0.85f
                    "VERY_NEAR" -> 1.2f
                    "NEAR" -> 1.65f
                    else -> 2.2f
                }
                if (isScanning) {
                    pulsePhase = (pulsePhase + dt / cycleSec) % 1f
                }
                displayLevel += (targetLevel - displayLevel) * (dt * 10f).coerceIn(0.15f, 1f)
                invalidate()
                postOnAnimation(this)
            }
        }

        fun updateState(
            targetTitle: String,
            proximityCode: String,
            proximityLabel: String,
            signalLevel: Float,
            smoothedRssi: Float?,
            isStale: Boolean,
            isOutOfCase: Boolean,
            isScanning: Boolean
        ) {
            this.targetTitle = targetTitle
            this.proximityCode = proximityCode
            this.proximityLabel = proximityLabel
            this.targetLevel = signalLevel.coerceIn(0f, 1f)
            this.smoothedRssi = smoothedRssi
            this.isStale = isStale
            this.isOutOfCase = isOutOfCase
            this.isScanning = isScanning
            invalidate()
        }

        fun stopPulse() {
            removeCallbacks(animRunnable)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            lastFrameMs = android.os.SystemClock.uptimeMillis()
            removeCallbacks(animRunnable)
            postOnAnimation(animRunnable)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(animRunnable)
            super.onDetachedFromWindow()
        }

        private fun isNightMode(): Boolean =
            (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES

        private fun accentColor(): Int {
            if (isStale) return Color.parseColor("#8E8E93")
            return when (proximityCode) {
                "IMMEDIATE" -> Color.parseColor("#30D158")
                "VERY_NEAR" -> Color.parseColor("#3D9EB0")
                "NEAR" -> Color.parseColor("#0A84FF")
                "FAR" -> Color.parseColor("#FF9F0A")
                else -> Color.parseColor("#8E8E93")
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val dark = isNightMode()
            val accent = accentColor()
            val ar = Color.red(accent)
            val ag = Color.green(accent)
            val ab = Color.blue(accent)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h * 0.48f
            val maxR = minOf(w * 0.38f, h * 0.34f)
            val hasSignal = targetLevel > 0f && smoothedRssi != null

            // Target title + optional Out of case pill
            subTextPaint.textSize = 13.5f * d
            subTextPaint.color = if (dark) Color.parseColor("#E5E5EA") else Color.parseColor("#1C1C1E")
            val header = if (isOutOfCase) "$targetTitle  ·  Out of case" else targetTitle
            canvas.drawText(header, cx, 18f * d, subTextPaint)

            // 1. ColorOS 17 Compass outer luminous glass halo
            val haloR = maxR * 1.24f
            fillPaint.shader = android.graphics.RadialGradient(
                cx, cy, haloR,
                intArrayOf(
                    if (dark) Color.argb(14, 255, 255, 255) else Color.argb(10, 0, 0, 0),
                    if (dark) Color.argb(42, 235, 240, 255) else Color.argb(26, ar, ag, ab),
                    if (dark && !isStale && hasSignal) Color.argb(38, ar, ag, ab) else if (dark) Color.argb(32, 255, 255, 255) else Color.argb(16, 0, 0, 0),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0.55f, 0.78f, 0.86f, 1.0f),
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, haloR, fillPaint)

            // 2. Deep frosted Compass dial body
            fillPaint.shader = android.graphics.RadialGradient(
                cx, cy, maxR,
                if (dark) {
                    intArrayOf(
                        Color.parseColor("#242529"),
                        Color.parseColor("#18191C"),
                        Color.parseColor("#121316"),
                        Color.parseColor("#25272C")
                    )
                } else {
                    intArrayOf(
                        Color.parseColor("#FFFFFF"),
                        Color.parseColor("#F5F6F8"),
                        Color.parseColor("#ECEEF2"),
                        Color.parseColor("#E0E3EA")
                    )
                },
                floatArrayOf(0f, 0.62f, 0.90f, 1.0f),
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, maxR, fillPaint)
            fillPaint.shader = null

            // 3. Soft center accent radial glow behind dBm readout
            val innerGlowAlpha = if (!isStale && hasSignal) ((0.18f + 0.20f * displayLevel) * 255f).roundToInt() else 28
            fillPaint.shader = android.graphics.RadialGradient(
                cx, cy, maxR * 0.72f,
                intArrayOf(
                    Color.argb(innerGlowAlpha, ar, ag, ab),
                    Color.argb((innerGlowAlpha * 0.35f).roundToInt(), ar, ag, ab),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, maxR * 0.72f, fillPaint)
            fillPaint.shader = null

            // 4. Compass precision tick ring (72 ticks, every 6th major)
            val activeSweepDeg = 360f * displayLevel
            val tickOuter = maxR * 0.87f
            for (i in 0 until 72) {
                val deg = i * 5f
                val rad = Math.toRadians((deg - 90.0))
                val isMajor = i % 6 == 0
                val tickInner = if (isMajor) maxR * 0.76f else maxR * 0.805f
                val inActive = hasSignal && deg <= activeSweepDeg
                ringPaint.shader = null
                ringPaint.strokeWidth = if (isMajor) 1.5f * d else 1.0f * d
                ringPaint.color = when {
                    inActive && !isStale -> Color.argb(if (isMajor) 235 else 155, ar, ag, ab)
                    dark -> Color.argb(if (isMajor) 120 else 52, 255, 255, 255)
                    else -> Color.argb(if (isMajor) 95 else 42, 0, 0, 0)
                }
                val cosA = kotlin.math.cos(rad).toFloat()
                val sinA = kotlin.math.sin(rad).toFloat()
                canvas.drawLine(
                    cx + tickInner * cosA, cy + tickInner * sinA,
                    cx + tickOuter * cosA, cy + tickOuter * sinA,
                    ringPaint
                )
            }

            // 5. Outer specular glass double-bezel (bright top/bottom rim like ColorOS 17 Compass)
            ringPaint.shader = android.graphics.LinearGradient(
                cx, cy - maxR, cx, cy + maxR,
                if (dark) {
                    intArrayOf(
                        Color.argb(175, 255, 255, 255),
                        Color.argb(48, 255, 255, 255),
                        Color.argb(38, 255, 255, 255),
                        Color.argb(135, 255, 255, 255)
                    )
                } else {
                    intArrayOf(
                        Color.argb(210, 255, 255, 255),
                        Color.argb(55, 0, 0, 0),
                        Color.argb(40, 0, 0, 0),
                        Color.argb(180, 255, 255, 255)
                    )
                },
                floatArrayOf(0f, 0.34f, 0.66f, 1f),
                android.graphics.Shader.TileMode.CLAMP
            )
            ringPaint.strokeWidth = 2.0f * d
            canvas.drawCircle(cx, cy, maxR, ringPaint)
            ringPaint.shader = null

            // Inner frosted bezel + center readout ring
            ringPaint.color = if (dark) Color.argb(40, 255, 255, 255) else Color.argb(28, 0, 0, 0)
            ringPaint.strokeWidth = 1.1f * d
            canvas.drawCircle(cx, cy, maxR - 4.5f * d, ringPaint)
            canvas.drawCircle(cx, cy, maxR * 0.44f, ringPaint)

            // 6. Luminous sonar pulse wave while scanning
            if (isScanning) {
                val waveR = maxR * (0.42f + 0.56f * pulsePhase)
                val waveAlpha = ((1f - pulsePhase) * if (displayLevel > 0.02f) 130f else 60f).roundToInt().coerceIn(0, 255)
                ringPaint.color = Color.argb(waveAlpha / 3, ar, ag, ab)
                ringPaint.strokeWidth = 6.5f * d
                canvas.drawCircle(cx, cy, waveR, ringPaint)
                ringPaint.color = Color.argb(waveAlpha, ar, ag, ab)
                ringPaint.strokeWidth = 1.8f * d
                canvas.drawCircle(cx, cy, waveR, ringPaint)
            }

            // 7. Multi-pass glowing signal sweep arc + glowing tip orb
            if (displayLevel > 0.01f) {
                val arcR = maxR - 2.2f * d
                val rect = RectF(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
                val sweep = 360f * displayLevel
                arcPaint.color = Color.argb(44, ar, ag, ab)
                arcPaint.strokeWidth = 14f * d
                canvas.drawArc(rect, -90f, sweep, false, arcPaint)

                arcPaint.color = Color.argb(95, ar, ag, ab)
                arcPaint.strokeWidth = 8.5f * d
                canvas.drawArc(rect, -90f, sweep, false, arcPaint)

                arcPaint.color = accent
                arcPaint.strokeWidth = 4.0f * d
                canvas.drawArc(rect, -90f, sweep, false, arcPaint)

                arcPaint.color = Color.argb(120, 255, 255, 255)
                arcPaint.strokeWidth = 1.3f * d
                canvas.drawArc(rect, -90f, sweep, false, arcPaint)

                // Glowing leading tip orb
                val tipRad = Math.toRadians((-90.0 + sweep))
                val tx = cx + arcR * kotlin.math.cos(tipRad).toFloat()
                val ty = cy + arcR * kotlin.math.sin(tipRad).toFloat()
                fillPaint.shader = android.graphics.RadialGradient(
                    tx, ty, 10f * d,
                    intArrayOf(Color.WHITE, accent, Color.argb(75, ar, ag, ab), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.35f, 0.65f, 1f),
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawCircle(tx, ty, 10f * d, fillPaint)
                fillPaint.shader = null
            }

            // 8. Center dBm readout
            bigTextPaint.textSize = 31f * d
            bigTextPaint.color = if (hasSignal && !isStale) Color.WHITE else accent
            if (!dark && hasSignal && !isStale) bigTextPaint.color = accent
            val dBmText = if (hasSignal) String.format(Locale.US, "%.0f", smoothedRssi) else "–"
            canvas.drawText(dBmText, cx, cy + 7f * d, bigTextPaint)

            subTextPaint.textSize = 12f * d
            subTextPaint.color = if (dark) Color.parseColor("#AEAEB2") else Color.parseColor("#636366")
            canvas.drawText(if (hasSignal) "dBm" else "no signal", cx, cy + 24f * d, subTextPaint)

            // Bottom proximity label
            bigTextPaint.textSize = 15f * d
            bigTextPaint.color = accent
            canvas.drawText(proximityLabel, cx, h - 8f * d, bigTextPaint)
        }
    }

    private fun findByName(cls: Class<*>, name: String): Method? {
        var cur: Class<*>? = cls
        while (cur != null) {
            cur.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 1 }?.let {
                return it.apply { isAccessible = true }
            }
            cur = cur.superclass
        }
        return null
    }
}
