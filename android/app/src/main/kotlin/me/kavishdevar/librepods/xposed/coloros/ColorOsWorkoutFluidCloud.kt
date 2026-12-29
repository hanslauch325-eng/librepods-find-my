package me.kavishdevar.librepods.xposed.coloros

import android.animation.ValueAnimator
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.inspector.WindowInspector
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

internal const val WORKOUT_LIVE_STATE = "coloros_workout_live_state"
private const val WORKOUT_FLUID_ID = 268459901
private const val WORKOUT_FLUID_ID_STR = "268459901"
private const val WORKOUT_FLUID_TAG = "librepods_workout"
private const val FLUID_PROVIDER_AUTHORITY = "com.oplus.card.server.systemui.provider"
private const val TAG_HEART_VIEW = "lp_workout_capsule_heart"
private const val TAG_CARD_VIEW = "lp_workout_fluid_card"

internal data class WorkoutFluidState(
    val active: Boolean = false,
    val paused: Boolean = false,
    val bpm: Int = -1,
    val elapsedSeconds: Int = 0,
    val minBpm: Int = -1,
    val avgBpm: Int = -1,
    val maxBpm: Int = -1,
    val samples: IntArray = IntArray(0),
    val zoneCounts: IntArray = IntArray(5),
    val time: Long = 0L
) {
    fun encode(): JSONObject = JSONObject().apply {
        put("active", active)
        put("paused", paused)
        put("bpm", bpm)
        put("elapsed", elapsedSeconds)
        put("minBpm", minBpm)
        put("avgBpm", avgBpm)
        put("maxBpm", maxBpm)
        put("samples", JSONArray().apply { samples.forEach { put(it) } })
        put("zones", JSONArray().apply { zoneCounts.forEach { put(it) } })
        put("time", time)
    }

    companion object {
        fun decode(json: JSONObject): WorkoutFluidState {
            val samplesArr = json.optJSONArray("samples")
            val samples = if (samplesArr != null) {
                IntArray(samplesArr.length()) { samplesArr.optInt(it, 0) }
            } else {
                IntArray(0)
            }
            val zonesArr = json.optJSONArray("zones")
            val zones = IntArray(5) { idx -> zonesArr?.optInt(idx, 0) ?: 0 }
            return WorkoutFluidState(
                active = json.optBoolean("active", false),
                paused = json.optBoolean("paused", false),
                bpm = json.optInt("bpm", -1),
                elapsedSeconds = json.optInt("elapsed", 0),
                minBpm = json.optInt("minBpm", -1),
                avgBpm = json.optInt("avgBpm", -1),
                maxBpm = json.optInt("maxBpm", -1),
                samples = samples,
                zoneCounts = zones,
                time = json.optLong("time", 0L)
            )
        }
    }
}

/**
 * Renders the AirPods Workout Live Alert directly through ColorOS 17's native Fluid Cloud
 * (`com.oplus.card.server.systemui.provider` + `SystemUIPlugin`'s `CapsuleView` & `CardView`):
 * - Compact capsule: pumping red heart on the left + live `"<bpm> BPM"` on the right.
 * - Expanded Fluid Cloud card: pumping heart, live BPM, elapsed time, Pause/Resume & Stop buttons,
 *   live Workout Heart Rate Graph, Min/Avg/Max summary, and HR zone bar.
 */
internal class ColorOsWorkoutFluidCloud(private val host: ColorOsHost) {
    private val pluginHooked = AtomicBoolean(false)
    @Volatile private var latestState = WorkoutFluidState()
    @Volatile private var fluidPosted = false
    @Volatile private var cachedRusData: Any? = null
    @Volatile private var lastPostedBpmLen = -1

    private val capsuleRoots = mutableListOf<WeakReference<ViewGroup>>()
    private val heartViews = mutableListOf<WeakReference<WorkoutHeartPulseView>>()
    private val bpmTexts = mutableListOf<WeakReference<TextView>>()
    private val cardViews = mutableListOf<WeakReference<WorkoutFluidCardView>>()

    fun install() {
        runCatching {
            val mgrCls = host.loader.loadClass("com.oplus.systemui.statusbar.seeding.SeedlingPluginManager")
            for (m in mgrCls.declaredMethods) {
                if (m.name == "onPluginConnectedImpl" || m.name == "setSeedlingPlugin") {
                    host.module.hook(m).intercept { chain ->
                        val plugin = chain.args.firstOrNull()
                        if (plugin != null) {
                            installPluginHooks(plugin.javaClass.classLoader)
                        }
                        chain.proceed()
                    }
                } else if (m.name == "getSeedlingPlugin") {
                    host.module.hook(m).intercept { chain ->
                        val res = chain.proceed()
                        if (res != null && !pluginHooked.get()) {
                            installPluginHooks(res.javaClass.classLoader)
                        }
                        res
                    }
                }
            }
            Log.i(TAG, "ColorOS Workout Fluid Cloud SeedlingPluginManager hooks installed")
        }.onFailure { Log.w(TAG, "SeedlingPluginManager hook unavailable", it) }
    }

    private fun installPluginHooks(pluginLoader: ClassLoader?) {
        if (pluginLoader == null || !pluginHooked.compareAndSet(false, true)) return
        Log.i(TAG, "Installing Workout Fluid Cloud hooks in SystemUIPlugin (${pluginLoader.javaClass.simpleName})")
        installWhitelistHook(pluginLoader)
        installCapsuleHooks(pluginLoader)
        installCardHooks(pluginLoader)
    }

    private fun installWhitelistHook(pluginLoader: ClassLoader) {
        runCatching {
            val wlCls = pluginLoader.loadClass("com.oplus.systemui.plugins.r8.du1")
            val mapField = wlCls.getDeclaredField("e").apply { isAccessible = true }

            val getEntry = wlCls.getDeclaredMethod("f", String::class.java)
            host.module.hook(getEntry).intercept { chain ->
                val key = chain.args.firstOrNull() as? String
                if (key != null && isWorkoutKey(key)) {
                    val existing = chain.proceed()
                    if (existing != null) return@intercept existing
                    @Suppress("UNCHECKED_CAST")
                    val map = mapField.get(chain.thisObject) as? ConcurrentHashMap<String, Any>
                    val created = buildWorkoutRusData(key, map)
                    if (created != null) {
                        map?.put(key, created)
                        return@intercept created
                    }
                }
                chain.proceed()
            }

            val isAllowed = wlCls.getDeclaredMethod("a", String::class.java)
            host.module.hook(isAllowed).intercept { chain ->
                val key = chain.args.firstOrNull() as? String
                if (key != null && isWorkoutKey(key)) return@intercept true
                chain.proceed()
            }
            Log.i(TAG, "Workout Fluid Cloud whitelist hook installed")
        }.onFailure { Log.w(TAG, "Workout Fluid Cloud whitelist hook failed", it) }
    }

    private fun buildWorkoutRusData(key: String, map: ConcurrentHashMap<String, Any>?): Any? {
        cachedRusData?.let { existing ->
            runCatching {
                existing.javaClass.getDeclaredField("a").apply { isAccessible = true }.set(existing, key)
            }
            return existing
        }
        val template = map?.get("default_com.android.systemui_10002")
            ?: map?.get("default_com.android.systemui_268451919")
            ?: map?.entries?.firstOrNull { it.key.startsWith("default_com.android.systemui_") }?.value
            ?: map?.values?.firstOrNull()
            ?: return null

        return runCatching {
            val unsafeCls = Class.forName("sun.misc.Unsafe")
            val theUnsafe = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val alloc = unsafeCls.getMethod("allocateInstance", Class::class.java)
            val copy = alloc.invoke(theUnsafe, template.javaClass)
            var c: Class<*>? = template.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    f.isAccessible = true
                    f.set(copy, f.get(template))
                }
                c = c.superclass
            }
            fun setF(name: String, value: Any?) {
                runCatching {
                    template.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(copy, value)
                }
            }
            setF("a", key)           // id
            setF("b", 1)             // updateStateEnable
            setF("c", 1)             // canDelete
            setF("d", 0)             // remindAlways (no loud heads-up on 1Hz updates)
            setF("l", -1L)           // customCapsuleDuration (-1 = stay visible until stopped)
            setF("r", 85.0f)         // liveAlertScore
            setF("s", 1)             // liveAlertLevel
            setF("z", 1)             // serviceType
            cachedRusData = copy
            Log.i(TAG, "Cloned RusBaseData template for workout Fluid Cloud ($key)")
            copy
        }.onFailure { Log.w(TAG, "Failed to clone RusBaseData", it) }.getOrNull()
    }

    private fun installCapsuleHooks(pluginLoader: ClassLoader) {
        runCatching {
            val capCls = pluginLoader.loadClass("com.oplus.systemui.plugins.seedling.capsule.ui.view.CapsuleView")
            val itemField = capCls.getDeclaredField("h").apply { isAccessible = true }
            val showingMethod = runCatching { capCls.getDeclaredMethod("getShowingKeyList") }.getOrNull()

            for (mName in listOf("onAttachedToWindow", "onMeasure")) {
                val m = capCls.declaredMethods.firstOrNull { it.name == mName } ?: continue
                host.module.hook(m).intercept { chain ->
                    val res = chain.proceed()
                    val view = chain.thisObject as? ViewGroup ?: return@intercept res
                    if (isWorkoutCapsuleView(view, itemField, showingMethod)) {
                        decorateCapsuleView(view)
                    }
                    res
                }
            }

            val containerCls = pluginLoader.loadClass("com.oplus.systemui.plugins.seedling.capsule.ui.view.CapsuleContainer")
            val onAdded = containerCls.declaredMethods.firstOrNull { it.name == "onViewAdded" && it.parameterCount == 1 }
            if (onAdded != null) {
                host.module.hook(onAdded).intercept { chain ->
                    val res = chain.proceed()
                    val child = chain.args.firstOrNull() as? ViewGroup
                    if (child != null && capCls.isInstance(child)) {
                        child.post {
                            if (isWorkoutCapsuleView(child, itemField, showingMethod)) {
                                decorateCapsuleView(child)
                            }
                        }
                    }
                    res
                }
            }
            Log.i(TAG, "Workout Fluid Cloud CapsuleView hooks installed")
        }.onFailure { Log.w(TAG, "Workout Fluid Cloud CapsuleView hooks failed", it) }
    }

    private fun isWorkoutCapsuleView(
        view: View,
        itemField: java.lang.reflect.Field,
        showingMethod: java.lang.reflect.Method?
    ): Boolean {
        val item = runCatching { itemField.get(view) }.getOrNull()
        if (item != null) {
            val key = runCatching {
                item.javaClass.getDeclaredField("a").apply { isAccessible = true }.get(item) as? String
            }.getOrNull()
            if (isWorkoutKey(key)) return true
        }
        val keys = runCatching { showingMethod?.invoke(view) as? List<*> }.getOrNull()
        if (keys?.any { isWorkoutKey(it?.toString()) } == true) return true
        return false
    }

    private fun decorateCapsuleView(capsuleRoot: ViewGroup) {
        val state = latestState
        trackRef(capsuleRoots, capsuleRoot)
        val existingHeart = capsuleRoot.findViewWithTag<WorkoutHeartPulseView>(TAG_HEART_VIEW)
        if (existingHeart != null) {
            existingHeart.updatePulse(state.bpm, state.paused)
            findCapsuleTextView(capsuleRoot)?.let { tv ->
                applyCapsuleBpmText(tv, state)
                trackRef(bpmTexts, tv)
            }
            trackRef(heartViews, existingHeart)
            return
        }

        // Replace the left placeholder ImageView with our smoothly pumping vector heart
        val iconView = findFirstView(capsuleRoot, ImageView::class.java)
        val iconParent = iconView?.parent as? ViewGroup
        if (iconView != null && iconParent != null) {
            val idx = iconParent.indexOfChild(iconView)
            val dp = capsuleRoot.resources.displayMetrics.density
            val sizePx = (18f * dp).toInt().coerceAtLeast(
                min(iconView.layoutParams?.width ?: 0, iconView.layoutParams?.height ?: 0)
                    .takeIf { it > 0 } ?: (18f * dp).toInt()
            )
            val lp = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            val heart = WorkoutHeartPulseView(capsuleRoot.context).apply {
                tag = TAG_HEART_VIEW
                layoutParams = if (iconParent is LinearLayout) lp else FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER)
                updatePulse(state.bpm, state.paused)
            }
            iconView.visibility = View.GONE
            iconParent.addView(heart, idx)
            trackRef(heartViews, heart)
        }

        // Format the right-side BPM TextView (skipping hidden TextViews inside left_section!)
        val tv = findCapsuleTextView(capsuleRoot)
        if (tv != null) {
            tv.fontFeatureSettings = "tnum"
            tv.maxLines = 1
            tv.isSingleLine = true
            tv.setTextColor(Color.WHITE)
            applyCapsuleBpmText(tv, state)
            trackRef(bpmTexts, tv)
        }
    }

    private fun findCapsuleTextView(root: ViewGroup): TextView? {
        val all = mutableListOf<TextView>()
        collectViews(root, TextView::class.java, all)
        if (all.isEmpty()) return null
        // 1. Exact match: TextView already holding "BPM" (from right_section's lastTitle)
        all.firstOrNull { it.text?.toString()?.contains("BPM", ignoreCase = true) == true }?.let { return it }
        // 2. Visible TextView inside right_section
        val rightSection = findViewByResName(root, "right_section")
        if (rightSection != null) {
            val rightTexts = mutableListOf<TextView>()
            collectViews(rightSection, TextView::class.java, rightTexts)
            rightTexts.firstOrNull { it.visibility == View.VISIBLE }?.let { return it }
            rightTexts.firstOrNull()?.let { return it }
        }
        // 3. Fallback: last visible TextView (left_section comes before right_section)
        return all.lastOrNull { it.visibility == View.VISIBLE && !it.text.isNullOrBlank() }
            ?: all.lastOrNull { it.visibility == View.VISIBLE }
            ?: all.last()
    }

    private fun findViewByResName(root: ViewGroup, resName: String): ViewGroup? {
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (c is ViewGroup) {
                if (c.id != View.NO_ID) {
                    val name = runCatching { c.resources.getResourceEntryName(c.id) }.getOrNull()
                    if (name == resName) return c
                }
                findViewByResName(c, resName)?.let { return it }
            }
        }
        return null
    }

    private fun <T : View> collectViews(root: ViewGroup, clazz: Class<T>, out: MutableList<T>) {
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (clazz.isInstance(c)) out.add(clazz.cast(c)!!)
            if (c is ViewGroup) collectViews(c, clazz, out)
        }
    }

    private fun <T : View> findFirstView(root: ViewGroup, clazz: Class<T>): T? {
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (clazz.isInstance(c)) return clazz.cast(c)
            if (c is ViewGroup) {
                val found = findFirstView(c, clazz)
                if (found != null) return found
            }
        }
        return null
    }

    private fun installCardHooks(pluginLoader: ClassLoader) {
        runCatching {
            val cardCls = pluginLoader.loadClass("com.oplus.systemui.plugins.seedling.card.ui.view.CardView")
            val ps1Cls = pluginLoader.loadClass("com.oplus.systemui.plugins.r8.ps1")
            val attachMethod = cardCls.getDeclaredMethod("f", ps1Cls)
            val keyAField = ps1Cls.getDeclaredField("a").apply { isAccessible = true }
            val keyBField = ps1Cls.getDeclaredField("b").apply { isAccessible = true }
            val contentField = ps1Cls.getDeclaredField("c").apply { isAccessible = true }

            host.module.hook(attachMethod).intercept { chain ->
                val ps1 = chain.args.firstOrNull()
                if (ps1 != null) {
                    val keyA = runCatching { keyAField.get(ps1) as? String }.getOrNull()
                    val keyB = runCatching { keyBField.get(ps1) as? String }.getOrNull()
                    if (isWorkoutKey(keyA) || isWorkoutKey(keyB)) {
                        val cardView = chain.thisObject as? ViewGroup
                        val origContent = runCatching { contentField.get(ps1) as? View }.getOrNull()
                        val ctx = cardView?.context ?: origContent?.context
                        if (ctx != null) {
                            val customCard = WorkoutFluidCardView(ctx) { kind, value ->
                                sendControl(kind, value)
                            }.apply {
                                tag = TAG_CARD_VIEW
                                updateState(latestState)
                            }
                            contentField.set(ps1, customCard)
                            trackRef(cardViews, customCard)
                            Log.i(TAG, "Injected WorkoutFluidCardView into native ColorOS Fluid Cloud CardView")
                        }
                    }
                }
                chain.proceed()
            }
            Log.i(TAG, "Workout Fluid Cloud CardView hooks installed")
        }.onFailure { Log.w(TAG, "Workout Fluid Cloud CardView hooks failed", it) }
    }

    fun onWorkoutStateJson(raw: String?) {
        if (raw.isNullOrBlank()) return
        val state = runCatching { WorkoutFluidState.decode(JSONObject(raw)) }.getOrNull() ?: return
        val stale = state.time > 0L && (System.currentTimeMillis() - state.time) > 120_000L
        if (!host.isEnabled() || !state.active || stale) {
            latestState = state.copy(active = false)
            if (fluidPosted) {
                cancelFluidAlert()
            }
            return
        }

        latestState = state
        val bpmText = formatCapsuleBpm(state)

        if (!fluidPosted) {
            lastPostedBpmLen = bpmText.length
            sendFluidAlert(state)
            scheduleWindowCapsuleCheck()
        } else {
            // Live in-place update on all active capsule + expanded card views (0 flicker!)
            val hadCapsule = updateLiveViews(state)
            // If BPM digit width changed (e.g. "-- BPM" -> "84 BPM" or "99 BPM" -> "102 BPM"),
            // also let Fluid Cloud recalculate the pill width smoothly.
            if (!hadCapsule || bpmText.length != lastPostedBpmLen) {
                lastPostedBpmLen = bpmText.length
                sendFluidAlert(state)
                if (!hadCapsule) scheduleWindowCapsuleCheck()
            }
        }
    }

    private fun updateLiveViews(state: WorkoutFluidState): Boolean {
        var updatedCapsule = false
        pruneAndEach(capsuleRoots) { root ->
            if (root.isAttachedToWindow) {
                findCapsuleTextView(root)?.let { tv ->
                    applyCapsuleBpmText(tv, state)
                    trackRef(bpmTexts, tv)
                    updatedCapsule = true
                }
            }
        }
        pruneAndEach(heartViews) { hv ->
            if (hv.isAttachedToWindow) {
                hv.updatePulse(state.bpm, state.paused)
                updatedCapsule = true
            }
        }
        pruneAndEach(bpmTexts) { tv ->
            if (tv.isAttachedToWindow) {
                applyCapsuleBpmText(tv, state)
                updatedCapsule = true
            }
        }
        pruneAndEach(cardViews) { cv ->
            if (cv.isAttachedToWindow) {
                cv.updateState(state)
            }
        }
        return updatedCapsule
    }

    private fun scheduleWindowCapsuleCheck() {
        val delays = longArrayOf(180L, 450L, 900L)
        for (d in delays) {
            host.main.postDelayed({
                if (!latestState.active) return@postDelayed
                runCatching {
                    val hasHeart = synchronized(heartViews) { heartViews.any { it.get()?.isAttachedToWindow == true } }
                    if (hasHeart) return@runCatching
                    WindowInspector.getGlobalWindowViews().forEach { root ->
                        val title = (root.layoutParams as? WindowManager.LayoutParams)?.title?.toString()
                        if (title == "SeedlingCard" && root is ViewGroup) {
                            findAndDecorateWindowCapsule(root)
                        }
                    }
                }
            }, d)
        }
    }

    private fun findAndDecorateWindowCapsule(vg: ViewGroup) {
        if (vg.javaClass.simpleName == "CapsuleView") {
            val showing = runCatching {
                vg.javaClass.getMethod("getShowingKeyList").invoke(vg) as? List<*>
            }.getOrNull()
            if (showing?.any { isWorkoutKey(it?.toString()) } == true) {
                decorateCapsuleView(vg)
                return
            }
        }
        for (i in 0 until vg.childCount) {
            val c = vg.getChildAt(i)
            if (c is ViewGroup) findAndDecorateWindowCapsule(c)
        }
    }

    private fun systemUiApp(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    private fun sendFluidAlert(state: WorkoutFluidState) {
        val ctx = systemUiApp() ?: return
        runCatching {
            val sbn = buildWorkoutSbn(ctx, state)
            val bundle = Bundle().apply { putParcelable("content", sbn) }
            val result = ctx.contentResolver.call(
                FLUID_PROVIDER_AUTHORITY,
                "sendLiveAlert",
                null,
                bundle
            )
            fluidPosted = true
            Log.i(TAG, "Posted ColorOS Workout Fluid Cloud alert (bpm=${state.bpm}, res=$result)")
        }.onFailure { Log.w(TAG, "Failed to post ColorOS Workout Fluid Cloud alert", it) }
    }

    private fun cancelFluidAlert() {
        val ctx = systemUiApp() ?: return
        fluidPosted = false
        lastPostedBpmLen = -1
        synchronized(capsuleRoots) { capsuleRoots.clear() }
        synchronized(heartViews) { heartViews.clear() }
        synchronized(bpmTexts) { bpmTexts.clear() }
        synchronized(cardViews) { cardViews.clear() }
        runCatching {
            val sbn = buildWorkoutSbn(ctx, WorkoutFluidState(active = false))
            val bundle = Bundle().apply { putParcelable("content", sbn) }
            ctx.contentResolver.call(
                FLUID_PROVIDER_AUTHORITY,
                "cancelLiveAlert",
                null,
                bundle
            )
            Log.i(TAG, "Cancelled ColorOS Workout Fluid Cloud alert")
        }.onFailure { Log.w(TAG, "Failed to cancel ColorOS Workout Fluid Cloud alert", it) }
    }

    private fun buildWorkoutSbn(ctx: Context, state: WorkoutFluidState): StatusBarNotification {
        val bpmText = formatCapsuleBpm(state)
        val elapsedText = formatElapsed(state.elapsedSeconds)

        // Pick a valid SystemUI drawable so LA-CustomUiParser accepts the capsule & card cleanly;
        // our CapsuleView/CardView hooks immediately replace it with the pumping red heart + graph.
        val placeholderIcon = if (ctx.resources.getIdentifier("flashlight_open", "drawable", "com.android.systemui") != 0) {
            "drawable/flashlight_open"
        } else {
            "drawable/ic_qs_bluetooth"
        }

        val optionsJson = JSONObject().apply {
            put("isMilestone", true)
            put("dataSourcePkgName", "com.android.systemui")
            put("remindType", 0)
            put("showHostMap", JSONArray().apply { put(8); put(16) })
            put("lockScreenShowHostMap", JSONArray().apply { put(8); put(16) })
            put("ignoreEntry", 2)
            put("requestLockScreenImmersive", 0)
            put("immersiveCardType", 0)
        }.toString()

        val capsuleJson = JSONObject().apply {
            put("capsuleData", JSONObject().apply {
                put("type", "t_sym")
                put("firstIcon", JSONObject().apply {
                    put("iconData", JSONObject().apply {
                        put("icon", placeholderIcon)
                        put("size", "SMALL")
                        put("shape", "CIRCLE")
                    })
                })
                put("lastTitle", JSONObject().apply {
                    put("text", bpmText)
                    put("desc", bpmText)
                    put("position", 0)
                })
            })
        }.toString()

        val cardJson = JSONObject().apply {
            put("primaryData", JSONObject().apply {
                put("type", "t_standard")
                put("icon", JSONObject().apply {
                    put("iconData", JSONObject().apply {
                        put("icon", placeholderIcon)
                        put("size", "SMALL")
                        put("shape", "CIRCLE")
                    })
                })
                put("title", JSONObject().apply {
                    put("type", "LabelText")
                    put("text", if (state.bpm > 0) "${state.bpm} BPM" else "Workout")
                    put("textColor", "#E6FFFFFF")
                    put("textSize", 16)
                })
                put("labels", JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "LabelText")
                        put("text", elapsedText)
                        put("textColor", "#8AFFFFFF")
                        put("textSize", 13)
                    })
                })
            })
        }.toString()

        val smallIconRes = ctx.resources.getIdentifier("flashlight_open", "drawable", "com.android.systemui")
            .takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info

        val extras = Bundle().apply {
            putString("oplusLiveAlertOptions", optionsJson)
            putString("oplus.livealert.capsule", capsuleJson)
            putString("oplus.livealert.card", cardJson)
        }

        val notif = Notification.Builder(ctx, "live_alert")
            .setSmallIcon(smallIconRes)
            .setContentTitle("Workout")
            .setContentText("$bpmText · $elapsedText")
            .setAutoCancel(false)
            .setOngoing(true)
            .addExtras(extras)
            .build()

        @Suppress("DEPRECATION")
        return StatusBarNotification(
            "com.android.systemui",
            "com.android.systemui",
            WORKOUT_FLUID_ID,
            WORKOUT_FLUID_TAG,
            Process.myUid(),
            0,
            0,
            notif,
            Process.myUserHandle(),
            System.currentTimeMillis()
        )
    }

    private fun isWorkoutKey(key: String?): Boolean =
        key != null && (key.contains(WORKOUT_FLUID_ID_STR) || key.contains(WORKOUT_FLUID_TAG))

    private fun applyCapsuleBpmText(tv: TextView, state: WorkoutFluidState) {
        val text = formatCapsuleBpm(state)
        if (tv.text?.toString() != text) {
            tv.text = text
            tv.requestLayout()
            tv.invalidate()
        }
        tv.alpha = if (state.paused) 0.65f else 1f
    }

    private fun formatCapsuleBpm(state: WorkoutFluidState): String =
        if (state.bpm > 0) "${state.bpm} BPM" else "-- BPM"

    private fun sendControl(kind: String, value: Int) {
        val app = systemUiApp() ?: return
        runCatching {
            app.sendColorOsControl(
                Intent(ACTION_COLOROS_CONTROL)
                    .setPackage("me.kavishdevar.librepods")
                    .putExtra("kind", kind)
                    .putExtra("value", value)
            )
        }.onFailure { Log.w(TAG, "Workout Fluid Cloud control broadcast failed", it) }
    }

    private fun <T : Any> trackRef(list: MutableList<WeakReference<T>>, item: T) {
        synchronized(list) {
            list.removeAll { it.get() == null }
            if (list.none { it.get() === item }) list.add(WeakReference(item))
        }
    }

    private inline fun <T : Any> pruneAndEach(list: MutableList<WeakReference<T>>, block: (T) -> Unit) {
        val snap = synchronized(list) {
            list.removeAll { it.get() == null }
            list.mapNotNull { it.get() }
        }
        snap.forEach(block)
    }
}

private fun formatElapsed(totalSeconds: Int): String {
    val s = totalSeconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
    else String.format(Locale.US, "%02d:%02d", m, sec)
}

/**
 * Crisp vector red heart with a realistic physiological lub-dub pumping animation whose cycle
 * speed tracks the live heart rate BPM.
 */
private class WorkoutHeartPulseView(context: Context) : View(context) {
    private val heartPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF3B30")
        style = Paint.Style.FILL
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
        style = Paint.Style.FILL
    }
    private val path = Path()
    private var pulseScale = 1f
    private var currentBpm = 72
    private var paused = false

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 830L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            val t = anim.animatedValue as Float
            pulseScale = when {
                t < 0.13f -> 1f + 0.24f * (t / 0.13f)
                t < 0.25f -> 1.24f - 0.26f * ((t - 0.13f) / 0.12f)
                t < 0.36f -> 0.98f + 0.16f * ((t - 0.25f) / 0.11f)
                t < 0.52f -> 1.14f - 0.14f * ((t - 0.36f) / 0.16f)
                else -> 1f
            }
            invalidate()
        }
    }

    fun updatePulse(bpm: Int, isPaused: Boolean) {
        paused = isPaused
        if (bpm > 0) currentBpm = bpm
        val targetMs = (60_000L / currentBpm.coerceIn(48, 185)).coerceIn(330L, 1250L)
        if (kotlin.math.abs(animator.duration - targetMs) > 45L) {
            animator.duration = targetMs
        }
        alpha = if (isPaused) 0.55f else 1f
        if (isPaused) {
            if (animator.isRunning) animator.pause()
            pulseScale = 1f
            invalidate()
        } else if (isAttachedToWindow) {
            if (animator.isPaused) animator.resume()
            else if (!animator.isStarted) animator.start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!paused && !animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.52f
        val s = min(w, h) * 0.37f * pulseScale

        path.reset()
        path.moveTo(cx, cy + s * 0.92f)
        path.cubicTo(cx - s * 1.15f, cy + s * 0.22f, cx - s * 1.18f, cy - s * 0.68f, cx - s * 0.52f, cy - s * 0.82f)
        path.cubicTo(cx - s * 0.18f, cy - s * 0.89f, cx, cy - s * 0.55f, cx, cy - s * 0.36f)
        path.cubicTo(cx, cy - s * 0.55f, cx + s * 0.18f, cy - s * 0.89f, cx + s * 0.52f, cy - s * 0.82f)
        path.cubicTo(cx + s * 1.18f, cy - s * 0.68f, cx + s * 1.15f, cy + s * 0.22f, cx, cy + s * 0.92f)
        path.close()

        canvas.drawPath(path, heartPaint)
        canvas.drawCircle(cx - s * 0.42f, cy - s * 0.36f, s * 0.14f, sheenPaint)
    }
}

/**
 * Expanded ColorOS 17 Fluid Cloud Workout Card:
 * Shows pumping heart, live BPM, elapsed duration, Pause/Resume & Stop actions,
 * live Workout Heart Rate Graph, Min/Avg/Max stats, and HR zone distribution bar.
 */
private class WorkoutFluidCardView(
    context: Context,
    private val onControl: (kind: String, value: Int) -> Unit
) : LinearLayout(context) {
    private val dp = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private val heartView: WorkoutHeartPulseView
    private val bpmText: TextView
    private val subtitleText: TextView
    private val timerText: TextView
    private val pauseButton: TextView
    private val endButton: TextView
    private val statsText: TextView
    private val zoneBar: WorkoutZoneBarView

    private var state = WorkoutFluidState()

    init {
        orientation = VERTICAL
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        setPadding(16.dpPx(), 14.dpPx(), 16.dpPx(), 14.dpPx())

        // 1. Header Row (Heart + Live BPM on left, elapsed timer on right)
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        heartView = WorkoutHeartPulseView(context).apply {
            layoutParams = LayoutParams(26.dpPx(), 26.dpPx()).apply {
                marginEnd = 8.dpPx()
            }
        }
        header.addView(heartView)

        val titleCol = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        bpmText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            maxLines = 1
        }
        subtitleText = TextView(context).apply {
            setTextColor(Color.parseColor("#99FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
        }
        titleCol.addView(bpmText)
        titleCol.addView(subtitleText)
        header.addView(titleCol)

        timerText = TextView(context).apply {
            setTextColor(Color.parseColor("#E6FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        header.addView(timerText)
        addView(header)

        // 2. Stats + HR Zone bar
        statsText = TextView(context).apply {
            setTextColor(Color.parseColor("#E6FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            setShadowLayer(4f, 0f, 1f, Color.parseColor("#99000000"))
            maxLines = 1
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 10.dpPx()
            }
        }
        addView(statsText)

        zoneBar = WorkoutZoneBarView(context).apply {
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 5.dpPx()).apply {
                topMargin = 6.dpPx()
            }
        }
        addView(zoneBar)

        // 4. ColorOS 17 Capsule Action Buttons: Pause / Resume + End
        val actionRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 12.dpPx()
            }
        }

        fun makeCapsuleButton(bgColor: Int, textColor: Int, marginEndDp: Int): TextView =
            TextView(context).apply {
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 20f * dp
                    setColor(bgColor)
                }
                layoutParams = LayoutParams(0, 38.dpPx(), 1f).apply {
                    if (marginEndDp > 0) marginEnd = marginEndDp.dpPx()
                }
            }

        pauseButton = makeCapsuleButton(
            bgColor = Color.parseColor("#CCFFFFFF"),
            textColor = Color.BLACK,
            marginEndDp = 10
        ).apply {
            setOnClickListener {
                if (state.paused) onControl("workout_resume", 1)
                else onControl("workout_pause", 1)
            }
        }

        endButton = makeCapsuleButton(
            bgColor = Color.parseColor("#E0FF6B63"),
            textColor = Color.BLACK,
            marginEndDp = 0
        ).apply {
            setOnClickListener { onControl("workout_toggle", 0) }
        }

        actionRow.addView(pauseButton)
        actionRow.addView(endButton)
        addView(actionRow)

        setOnClickListener { onControl("open_workout", 1) }
    }

    fun updateState(newState: WorkoutFluidState) {
        state = newState
        val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
        heartView.updatePulse(newState.bpm, newState.paused)

        val sb = SpannableStringBuilder()
        val numStr = if (newState.bpm > 0) newState.bpm.toString() else "--"
        sb.append(numStr)
        val unitStart = sb.length
        sb.append(" BPM")
        sb.setSpan(ForegroundColorSpan(Color.parseColor("#A6FFFFFF")), unitStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.NORMAL), unitStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        bpmText.text = sb

        subtitleText.text = when {
            newState.paused -> if (isDe) "Workout pausiert" else "Workout paused"
            newState.bpm > 0 -> if (isDe) "AirPods Herzfrequenz" else "AirPods Heart Rate"
            else -> if (isDe) "Herzfrequenz wird gemessen…" else "Measuring heart rate…"
        }
        timerText.text = formatElapsed(newState.elapsedSeconds)
        pauseButton.text = if (newState.paused) {
            if (isDe) "Fortsetzen" else "Resume"
        } else {
            if (isDe) "Pause" else "Pause"
        }
        endButton.text = if (isDe) "Beenden" else "End"

        val minS = if (newState.minBpm > 0) "${newState.minBpm}" else "--"
        val avgS = if (newState.avgBpm > 0) "${newState.avgBpm}" else "--"
        val maxS = if (newState.maxBpm > 0) "${newState.maxBpm}" else "--"
        statsText.text = if (isDe) {
            "Min $minS  ·  Ø $avgS  ·  Max $maxS BPM"
        } else {
            "Min $minS  ·  Avg $avgS  ·  Max $maxS BPM"
        }

        zoneBar.updateZones(newState.zoneCounts)
    }
}

private class WorkoutLiveGraphView(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private var samples = IntArray(0)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#660E1014")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#26FFFFFF")
        strokeWidth = 1f * dp
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B8FFFFFF")
        textSize = 10f * dp
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#80FFFFFF")
        textSize = 12f * dp
        textAlign = Paint.Align.CENTER
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF3B30")
        strokeWidth = 2.4f * dp
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4DFF3B30")
        style = Paint.Style.FILL
    }
    private val dotOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF3B30")
        style = Paint.Style.FILL
    }
    private val dotInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val bgRect = RectF()
    private val linePath = Path()
    private val fillPath = Path()

    fun updateSamples(newSamples: IntArray) {
        samples = newSamples
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val corner = 14f * dp
        bgRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(bgRect, corner, corner, bgPaint)

        val padLeft = 34f * dp
        val padRight = 12f * dp
        val padTop = 12f * dp
        val padBottom = 12f * dp
        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)
        val bottomY = padTop + chartH

        // Dynamic Y-axis bounds in clean 10-BPM steps
        val validMin = samples.filter { it > 0 }.minOrNull() ?: 60
        val validMax = samples.filter { it > 0 }.maxOrNull() ?: 100
        val dataLow = (validMin / 10) * 10
        val dataHigh = ((validMax + 9) / 10) * 10

        var axisLow = 50
        var axisHigh = 100
        if (dataHigh - dataLow <= 50) {
            when {
                dataHigh > axisHigh -> {
                    axisHigh = dataHigh
                    axisLow = dataHigh - 50
                }
                dataLow < axisLow -> {
                    axisLow = dataLow
                    axisHigh = dataLow + 50
                }
            }
        } else {
            axisLow = dataLow
            axisHigh = dataHigh
        }
        axisLow = axisLow.coerceAtLeast(30)
        axisHigh = axisHigh.coerceAtMost(210)
        val span = (axisHigh - axisLow).coerceAtLeast(10).toFloat()

        fun yOf(bpm: Int): Float = bottomY - chartH * ((bpm - axisLow).toFloat() / span).coerceIn(0f, 1f)

        val step = if (axisHigh - axisLow > 80) 20 else 10
        var v = axisLow
        while (v <= axisHigh) {
            val gy = yOf(v)
            canvas.drawLine(padLeft, gy, w - padRight, gy, gridPaint)
            canvas.drawText(v.toString(), 8f * dp, gy + 3.5f * dp, labelPaint)
            v += step
        }

        if (samples.size < 2) {
            val msg = if (Locale.getDefault().language.equals("de", ignoreCase = true)) {
                "Warte auf Herzfrequenzdaten…"
            } else {
                "Waiting for heart rate data…"
            }
            canvas.drawText(msg, padLeft + chartW * 0.5f, padTop + chartH * 0.54f, emptyPaint)
            if (samples.size == 1 && samples[0] > 0) {
                val px = padLeft + chartW * 0.5f
                val py = yOf(samples[0])
                canvas.drawCircle(px, py, 8f * dp, haloPaint)
                canvas.drawCircle(px, py, 4.2f * dp, dotOuterPaint)
                canvas.drawCircle(px, py, 2f * dp, dotInnerPaint)
            }
            return
        }

        val total = (samples.size - 1).toFloat()
        fun xOf(idx: Int): Float = padLeft + chartW * (idx / total)

        linePath.reset()
        fillPath.reset()
        var lastX = padLeft
        var lastY = bottomY
        for (i in samples.indices) {
            val x = xOf(i)
            val y = yOf(samples[i])
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, bottomY)
                fillPath.lineTo(x, y)
            } else {
                val prevX = xOf(i - 1)
                val prevY = yOf(samples[i - 1])
                val midX = (prevX + x) * 0.5f
                linePath.cubicTo(midX, prevY, midX, y, x, y)
                fillPath.cubicTo(midX, prevY, midX, y, x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, bottomY)
        fillPath.close()

        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, bottomY,
            Color.parseColor("#55FF3B30"),
            Color.parseColor("#00FF3B30"),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)

        // Glowing dot at newest reading
        canvas.drawCircle(lastX, lastY, 7.5f * dp, haloPaint)
        canvas.drawCircle(lastX, lastY, 4f * dp, dotOuterPaint)
        canvas.drawCircle(lastX, lastY, 1.9f * dp, dotInnerPaint)
    }
}

private class WorkoutZoneBarView(context: Context) : View(context) {
    private val zoneColors = intArrayOf(
        Color.parseColor("#FF34C759"),
        Color.parseColor("#FFFFCC00"),
        Color.parseColor("#FFFF9500"),
        Color.parseColor("#FFFF3B30"),
        Color.parseColor("#FFBF5AF2")
    )
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#24FFFFFF")
        style = Paint.Style.FILL
    }
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private var counts = IntArray(5)
    private val clipPath = Path()
    private val rect = RectF()

    fun updateZones(newCounts: IntArray) {
        counts = newCounts
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h * 0.5f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, bgPaint)

        val total = counts.sum()
        if (total <= 0) return

        val save = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.clipPath(clipPath)

        var x = 0f
        for (i in 0 until min(counts.size, zoneColors.size)) {
            val c = counts[i]
            if (c <= 0) continue
            val segW = max(2f, w * (c.toFloat() / total.toFloat()))
            segPaint.color = zoneColors[i]
            canvas.drawRect(x, 0f, x + segW, h, segPaint)
            x += segW
        }
        canvas.restoreToCount(save)
    }
}
