// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale

/**
 * Injects native ColorOS COUI preference cards at the bottom of AirpodsSettingPreferencesFragment:
 * clickable top title to rename, Device volume sync (OplusBluetoothDevice.is/setAbsoluteVolumeOn),
 * Device MAC address, and Disconnect + Unpair at the very bottom.
 */
internal class ColorOsNativeBluetoothPrefs(private val host: ColorOsHost) {
    private val keyCatVolSync = "lp_cat_vol_sync"
    private val keyVolSync = "lp_pref_vol_sync"
    private val keyCatMac = "lp_cat_mac"
    private val keyMac = "lp_pref_mac"
    private val keyCatUnpair = "lp_cat_unpair"
    private val keyUnpair = "lp_pref_unpair"

    // In-place native subpage navigation state
    private var activeSubpage: String? = null
    private var activeRestoreAction: ((Boolean) -> Unit)? = null
    private var activeEnforceSubpageHide: (() -> Unit)? = null
    private var activeOpenSubpage: ((String) -> Unit)? = null
    private var activeFragRef: java.lang.ref.WeakReference<Any>? = null

    fun onLiveStateUpdated() {
        val frag = activeFragRef?.get() ?: return
        host.main.post {
            runCatching {
                val liveState = host.active()?.state
                ColorOsNativeSubpages.onLiveStateUpdated(liveState)
                if (activeSubpage == "find_my" && liveState != null &&
                    ColorOsNativeSubpages.effectiveFindMySignedIn(liveState) != ColorOsNativeSubpages.lastFindMySignedIn
                ) {
                    activeRestoreAction?.invoke(false)
                    activeOpenSubpage?.invoke("find_my")
                    return@runCatching
                }
                if (activeSubpage != null) {
                    activeEnforceSubpageHide?.invoke()
                }
                refreshL2capLock(frag)
            }
        }
    }

    fun install() {
        ColorOsNativeSubpages.installSliderHook(host)
        runCatching {
            val fragCls = host.loader.loadClass(
                "com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingPreferencesFragment"
            )
            val onCreatePrefs = fragCls.getDeclaredMethod(
                "onCreatePreferences", Bundle::class.java, String::class.java
            )
            host.module.hook(onCreatePrefs).intercept { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { frag ->
                    activeSubpage = null
                    activeRestoreAction = null
                    activeEnforceSubpageHide = null
                    activeOpenSubpage = null
                    activeFragRef = java.lang.ref.WeakReference(frag)
                    runCatching { inject(frag) }
                        .onFailure { Log.w(TAG, "Could not inject Bluetooth prefs", it) }
                }
                result
            }
            val onResume = runCatching { fragCls.getDeclaredMethod("onResume") }.getOrNull()
            if (onResume != null) {
                host.module.hook(onResume).intercept { chain ->
                    val res = chain.proceed()
                    chain.thisObject?.let { frag ->
                        runCatching {
                            if (activeSubpage != null) {
                                activeEnforceSubpageHide?.invoke()
                                if (activeSubpage == "find_my") {
                                    val nowSignedIn = ColorOsNativeSubpages.effectiveFindMySignedIn(host.active()?.state)
                                    if (nowSignedIn != ColorOsNativeSubpages.lastFindMySignedIn) {
                                        activeRestoreAction?.invoke(false)
                                        activeOpenSubpage?.invoke("find_my")
                                    }
                                }
                                if (activeSubpage == "find_my_nearby") {
                                    val ctx = frag.javaClass.getMethod("getContext").invoke(frag) as? Context
                                    val mac = host.active()?.state?.macAddress.orEmpty()
                                    ctx?.sendColorOsControl(
                                        android.content.Intent(ACTION_COLOROS_CONTROL)
                                            .setPackage("me.kavishdevar.librepods")
                                            .putExtra("mac", mac)
                                            .putExtra("kind", "nearby_start")
                                            .putExtra("value", 1)
                                    )
                                }
                            } else {
                                refreshL2capLock(frag)
                                refreshVolSyncPref(frag)
                            }
                        }
                    }
                    res
                }
            }
            val onPause = runCatching { fragCls.getDeclaredMethod("onPause") }.getOrNull()
                ?: findMethod(fragCls, "onPause")
            if (onPause != null) {
                host.module.hook(onPause).intercept { chain ->
                    val res = chain.proceed()
                    if (activeSubpage == "find_my_nearby") {
                        runCatching {
                            val frag = chain.thisObject ?: return@runCatching
                            val ctx = frag.javaClass.getMethod("getContext").invoke(frag) as? Context
                            val mac = host.active()?.state?.macAddress.orEmpty()
                            ctx?.sendColorOsControl(
                                android.content.Intent(ACTION_COLOROS_CONTROL)
                                    .setPackage("me.kavishdevar.librepods")
                                    .putExtra("mac", mac)
                                    .putExtra("kind", "nearby_stop")
                                    .putExtra("value", 0)
                            )
                        }
                    }
                    res
                }
            }
        }.onFailure { Log.d(TAG, "AirpodsSettingPreferencesFragment not present for extra prefs") }

        // Intercept back/finish on AirpodsSettingActivity (including inherited Activity.finish) to pop in-place subpages first.
        runCatching {
            val actCls = host.loader.loadClass(
                "com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingActivity"
            )
            val finishMethod = findMethod(actCls, "finish")
            if (finishMethod != null) {
                host.module.hook(finishMethod).intercept { chain ->
                    val restore = activeRestoreAction
                    if (actCls.isInstance(chain.thisObject) && activeSubpage != null && restore != null) {
                        host.main.post { restore(true) }
                        null
                    } else {
                        chain.proceed()
                    }
                }
            }
            val onBack = findMethod(actCls, "onBackPressed")
            if (onBack != null) {
                host.module.hook(onBack).intercept { chain ->
                    val restore = activeRestoreAction
                    if (actCls.isInstance(chain.thisObject) && activeSubpage != null && restore != null) {
                        host.main.post { restore(true) }
                        null
                    } else {
                        chain.proceed()
                    }
                }
            }
        }.onFailure { Log.d(TAG, "AirpodsSettingActivity back hook unavailable", it) }
    }

    private fun refreshL2capLock(frag: Any) {
        val state = host.active()?.state
        val connected = state?.isConnected == true
        val findPref = frag.javaClass.getMethod("findPreference", CharSequence::class.java)

        if (activeSubpage != null) {
            // Live-sync switches inside the active subpage with LibrePods state
            if (state != null) {
                val subSwitches = mapOf(
                    "lp_sp_one_bud" to state.oneBudAnc,
                    "lp_sp_vol_swipe" to state.volumeSwipe,
                    "lp_sp_loud" to state.loudSoundReduction,
                    "lp_sp_ppe" to state.ppeEnabled,
                    "lp_sp_ha_en" to state.hearingAidEnabled,
                    "lp_sp_hg_en" to state.headGesturesEnabled,
                    "lp_sp_ht_recenter_auto" to state.appleRecenter,
                    "lp_sp_ht_flip" to state.flipPitchRoll,
                    "lp_sp_hr_meas" to (state.heartRateBpm > 0),
                    "lp_sp_hr_auto" to state.hrmAutoStart,
                    "lp_sp_tr_en" to state.trEnabled,
                    "lp_sp_tr_boost" to state.trBoost
                )
                for ((k, v) in subSwitches) {
                    findPref.invoke(frag, k)?.let { setChecked(it, v) }
                }
            }
            return
        }

        for (key in l2capKeys) {
            findPref.invoke(frag, key)?.let { setEnabled(it, connected) }
        }
        // Show inline Adaptive Audio slider directly below Noise Control modes only when Adaptive mode (4) is active
        findPref.invoke(frag, "lp_cat_adaptive_inline")?.let {
            setVisible(it, connected && state?.ancMode == 4)
        }
        // Show inline Noise Control Off toggle directly below Noise Control modes when Off Listening Mode is enabled
        findPref.invoke(frag, "lp_cat_noise_off_inline")?.let {
            setVisible(it, connected && state?.allowOffMode == true)
        }
        // Only show Charging Case Sounds toggle once Find My keys have been recovered from iCloud
        findPref.invoke(frag, "lp_pref_case_sounds")?.let {
            setVisible(it, state?.findMySignedIn == true)
        }
        // Live 2-way sync of all main-page switches from LibrePods state
        if (state != null) {
            val mainSwitches = mapOf(
                "lp_pref_noise_off" to (state.ancMode == 1),
                "lp_pref_adaptive_vol" to state.adaptiveVolume,
                "lp_pref_ca_pause" to state.caPauseMusic,
                "lp_pref_loud_sound" to state.loudSoundReduction,
                "lp_pref_smart_routing" to state.smartRouting,
                "lp_pref_disconnect_not_wearing" to state.disconnectNotWearing,
                "lp_pref_sleep_detect" to state.sleepDetection,
                "lp_pref_opt_charging" to state.optimizedCharging,
                "lp_pref_case_sounds" to state.caseChargingSounds,
                "lp_pref_allow_off" to state.allowOffMode,
                "lp_pref_hq_two_way" to state.highQualityTwoWay
            )
            for ((k, v) in mainSwitches) {
                findPref.invoke(frag, k)?.let { setChecked(it, v) }
            }
        }
    }

    private val l2capKeys = listOf(
        "lp_pref_adaptive_strength",
        "lp_pref_noise_off",
        "lp_pref_adaptive_vol",
        "lp_pref_loud_sound",
        "lp_pref_ca_pause",
        "lp_pref_hq_two_way",
        "lp_pref_sleep_detect",
        "lp_pref_opt_charging",
        "lp_pref_allow_off",
        "lp_sub_press_hold",
        "lp_sub_call_ctrl",
        "lp_sub_camera_ctrl",
        "lp_sub_mic",
        "lp_sub_access",
        "lp_sub_hearing",
        "lp_feat_eq",
        "lp_feat_hr",
        "lp_feat_ht",
        "lp_feat_ha",
        "lp_feat_trans"
    )

    private fun isDe(): Boolean = Locale.getDefault().language.equals("de", ignoreCase = true)
    private fun loc(en: String, de: String): String = if (isDe()) de else en

    private fun resolveDevice(frag: Any, ctx: Context): BluetoothDevice? {
        runCatching {
            val getAct = frag.javaClass.getMethod("getActivity")
            val act = getAct.invoke(frag) as? Activity
            val extraDev = act?.intent?.getParcelableExtra<BluetoothDevice>("device")
            if (extraDev != null) return extraDev
            val addr = act?.intent?.getStringExtra("address")
                ?: host.active()?.state?.macAddress
                ?: return null
            val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
            return adapter?.bondedDevices?.firstOrNull { it.address.equals(addr, ignoreCase = true) }
        }
        return null
    }

    private fun inject(frag: Any) {
        val getContext = frag.javaClass.getMethod("getContext")
        val ctx = getContext.invoke(frag) as? Context ?: return
        val getScreen = frag.javaClass.getMethod("getPreferenceScreen")
        val screen = getScreen.invoke(frag) ?: return
        val findPref = frag.javaClass.getMethod("findPreference", CharSequence::class.java)
        if (findPref.invoke(frag, keyCatVolSync) != null) return

        val device = resolveDevice(frag, ctx)
        val mac = device?.address ?: host.active()?.state?.macAddress ?: return
        val cl = host.loader

        val catCls = cl.loadClass("com.coui.appcompat.preference.COUIPreferenceCategory")
        val prefCls = cl.loadClass("com.coui.appcompat.preference.COUIPreference")
        val switchCls = cl.loadClass("com.coui.appcompat.preference.COUISwitchPreference")

        fun newPref(cls: Class<*>): Any =
            runCatching {
                cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
                    .newInstance(ctx, null)
            }.getOrElse {
                cls.getConstructor(Context::class.java).newInstance(ctx)
            }

        // Make the big AirPods title at the top of AirpodsSettingActivity clickable to rename.
        if (device != null) {
            host.main.post {
                runCatching {
                    val act = frag.javaClass.getMethod("getActivity").invoke(frag) as? Activity ?: return@runCatching
                    val tv = act.javaClass.getDeclaredMethod("getTvDevName")
                        .apply { isAccessible = true }
                        .invoke(act) as? TextView ?: return@runCatching
                    tv.isClickable = true
                    tv.setOnClickListener {
                        if (activeSubpage == null) showRenameDialog(act, device, tv)
                    }
                }.onFailure { Log.w(TAG, "Could not attach click listener to tvDevName", it) }
            }
        }

        val liveState = host.active()?.state

        fun sendControl(kind: String, enabled: Boolean) {
            runCatching {
                ctx.sendColorOsControl(
                    android.content.Intent(ACTION_COLOROS_CONTROL)
                        .setPackage("me.kavishdevar.librepods")
                        .putExtra("mac", mac)
                        .putExtra("kind", kind)
                        .putExtra("value", if (enabled) 1 else 0)
                )
            }
        }

        val l2capConnected = liveState?.isConnected == true

        fun addSwitch(
            parentCat: Any,
            key: String,
            order: Int,
            titleEn: String,
            titleDe: String,
            summaryEn: String?,
            summaryDe: String?,
            checked: Boolean,
            kind: String,
            requiresL2cap: Boolean = true
        ) {
            val p = newPref(switchCls).apply {
                setKey(this, key)
                setTitle(this, loc(titleEn, titleDe))
                if (summaryEn != null && summaryDe != null) {
                    setSummary(this, loc(summaryEn, summaryDe))
                }
                setPersistent(this, false)
                setIconSpaceReserved(this, false)
                setChecked(this, checked)
                setEnabled(this, !requiresL2cap || l2capConnected)
                setOrder(this, order)
                setOnChange(this, cl) { enabled ->
                    sendControl(kind, enabled)
                    true
                }
            }
            addPref(parentCat, p)
        }

        val jumpCls = runCatching { cl.loadClass("com.coui.appcompat.preference.COUIJumpPreference") }
            .getOrDefault(prefCls)

        fun launchFeature(feature: String) {
            runCatching {
                val intent = if (feature == "app_settings") {
                    android.content.Intent()
                        .setClassName("me.kavishdevar.librepods", "me.kavishdevar.librepods.presentation.activities.MainActivity")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                } else {
                    android.content.Intent()
                        .setClassName("me.kavishdevar.librepods", "me.kavishdevar.librepods.presentation.activities.ColorOsFeatureActivity")
                        .putExtra("extra_feature", feature)
                        .putExtra("extra_mac", mac)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
            }.onFailure { Log.w(TAG, "Could not launch feature $feature", it) }
        }

        fun openInPlaceSubpage(subpage: String) {
            activeOpenSubpage = ::openInPlaceSubpage
            val act = runCatching { frag.javaClass.getMethod("getActivity").invoke(frag) as? Activity }.getOrNull()
                ?: return
            if (activeSubpage != null) return
            activeSubpage = subpage

            val scrollId = act.resources.getIdentifier("nested_scrollview", "id", act.packageName)
            val scrollView = if (scrollId != 0) act.findViewById<android.view.View>(scrollId) else null
            val savedScrollY = scrollView?.scrollY ?: 0

            val getCount = findMethod(screen.javaClass, "getPreferenceCount")
                ?: findMethod(screen.javaClass, "b1")
            val getAt = findMethod(screen.javaClass, "getPreference", java.lang.Integer.TYPE)
                ?: findMethod(screen.javaClass, "a1", java.lang.Integer.TYPE)
            val count = (getCount?.invoke(screen) as? Int) ?: 0
            val hiddenMain = mutableListOf<Any>()
            for (i in 0 until count) {
                val p = getAt?.invoke(screen, i) ?: continue
                if (isVisible(p)) {
                    hiddenMain.add(p)
                    setVisible(p, false)
                }
            }

            // Hide main hero views & set title to subpage name
            val tvTitle = runCatching {
                act.javaClass.getDeclaredMethod("getTvDevName").apply { isAccessible = true }.invoke(act) as? TextView
            }.getOrNull()
            val prevTitle = tvTitle?.text
            tvTitle?.text = ColorOsNativeSubpages.titleFor(subpage)

            val heroViews = listOf("getImgPoster", "getLlBattery", "getNoiseSelector").mapNotNull { g ->
                runCatching {
                    act.javaClass.getDeclaredMethod(g).apply { isAccessible = true }.invoke(act) as? android.view.View
                }.getOrNull()
            }
            val prevVis = heroViews.map { it.visibility }
            heroViews.forEach { it.visibility = android.view.View.GONE }

            val addedCats = ColorOsNativeSubpages.populate(
                ctx,
                cl,
                screen,
                subpage,
                host.active()?.state,
                onOpenFeature = { feat -> launchFeature(feat) },
                onOpenSubpage = { next ->
                    activeRestoreAction?.invoke(false)
                    openInPlaceSubpage(next)
                },
                onControlText = { kind, value, text ->
                    runCatching {
                        ctx.sendColorOsControl(
                            android.content.Intent(ACTION_COLOROS_CONTROL)
                                .setPackage("me.kavishdevar.librepods")
                                .putExtra("mac", mac)
                                .putExtra("kind", kind)
                                .putExtra("value", value)
                                .putExtra("extra_text", text)
                        )
                    }
                }
            ) { kind, value ->
                runCatching {
                    ctx.sendColorOsControl(
                        android.content.Intent(ACTION_COLOROS_CONTROL)
                            .setPackage("me.kavishdevar.librepods")
                            .putExtra("mac", mac)
                            .putExtra("kind", kind)
                            .putExtra("value", value)
                    )
                }
            }

            val enforceHide: () -> Unit = {
                if (activeSubpage == subpage) {
                    runCatching {
                        heroViews.forEach { it.visibility = android.view.View.GONE }
                        tvTitle?.text = ColorOsNativeSubpages.titleFor(subpage)
                        hiddenMain.forEach { setVisible(it, false) }
                        listOf("cat_airpods_disconnect", "pref_airpods_bottom_disconnect_gap").forEach { k ->
                            findPref.invoke(frag, k)?.let { p ->
                                if (p !in hiddenMain && isVisible(p)) hiddenMain.add(p)
                                setVisible(p, false)
                            }
                        }
                    }
                }
            }
            activeEnforceSubpageHide = enforceHide

            // Scroll to top before the first frame is drawn (zero jump/choppy transition)
            scrollView?.let { sv ->
                val vto = sv.viewTreeObserver
                vto.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (sv.viewTreeObserver.isAlive) sv.viewTreeObserver.removeOnPreDrawListener(this)
                        sv.scrollTo(0, 0)
                        return true
                    }
                })
            }
            host.main.post {
                if (activeSubpage != subpage) return@post
                runCatching {
                    enforceHide()
                    val rv = frag.javaClass.getMethod("getListView").invoke(frag)
                    rv?.javaClass?.getMethod("scrollToPosition", java.lang.Integer.TYPE)?.invoke(rv, 0)
                    scrollView?.scrollTo(0, 0)
                }
            }

            // Register Android 14+ Predictive Back Animation Callback on the Activity
            var backCallback: android.window.OnBackInvokedCallback? = null
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                runCatching {
                    val cb = object : android.window.OnBackAnimationCallback {
                        override fun onBackStarted(backEvent: android.window.BackEvent) {
                            scrollView?.animate()?.cancel()
                        }

                        override fun onBackProgressed(backEvent: android.window.BackEvent) {
                            val p = backEvent.progress
                            scrollView?.let { sv ->
                                val dir = if (backEvent.swipeEdge == android.window.BackEvent.EDGE_RIGHT) -1f else 1f
                                sv.translationX = dir * p * sv.width * 0.22f
                                sv.alpha = (1f - p * 0.35f).coerceIn(0.6f, 1f)
                            }
                        }

                        override fun onBackCancelled() {
                            scrollView?.animate()?.translationX(0f)?.alpha(1f)?.setDuration(160L)?.start()
                        }

                        override fun onBackInvoked() {
                            activeRestoreAction?.invoke(true)
                        }
                    }
                    act.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                        cb
                    )
                    backCallback = cb
                }
            }

            activeRestoreAction = { restoreScroll ->
                activeSubpage = null
                activeRestoreAction = null
                activeEnforceSubpageHide = null
                ColorOsNativeSubpages.onSubpageClosed(ctx, mac)
                if (android.os.Build.VERSION.SDK_INT >= 34 && backCallback != null) {
                    runCatching { act.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback!!) }
                }
                scrollView?.animate()?.cancel()
                scrollView?.translationX = 0f
                scrollView?.alpha = 1f
                addedCats.forEach { removePref(screen, it) }
                hiddenMain.forEach { setVisible(it, true) }
                if (prevTitle != null) tvTitle?.text = prevTitle
                heroViews.forEachIndexed { i, v -> v.visibility = prevVis[i] }
                refreshL2capLock(frag)
                // Restore exact scroll position BEFORE the first frame is drawn (zero flash at top!)
                if (restoreScroll && scrollView != null) {
                    val sv = scrollView
                    sv.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                        private var passes = 0
                        override fun onPreDraw(): Boolean {
                            sv.scrollTo(0, savedScrollY)
                            passes++
                            if (passes >= 2 || sv.scrollY == savedScrollY) {
                                if (sv.viewTreeObserver.isAlive) sv.viewTreeObserver.removeOnPreDrawListener(this)
                            }
                            return true
                        }
                    })
                }
            }
        }

        fun addJumpRow(
            parentCat: Any,
            key: String,
            order: Int,
            titleEn: String,
            titleDe: String,
            summaryEn: String? = null,
            summaryDe: String? = null,
            requiresL2cap: Boolean = true,
            onClick: () -> Unit
        ) {
            val p = newPref(jumpCls).apply {
                setKey(this, key)
                setTitle(this, loc(titleEn, titleDe))
                if (summaryEn != null && summaryDe != null) setSummary(this, loc(summaryEn, summaryDe))
                setPersistent(this, false)
                setIconSpaceReserved(this, false)
                setEnabled(this, !requiresL2cap || l2capConnected)
                setOrder(this, order)
                setOnClick(this, cl, onClick)
            }
            addPref(parentCat, p)
        }

        // 0. Inline Adaptive Audio slider directly below the Noise cancellation / Adaptive / Transparency row
        // (visible only when Adaptive mode is active).
        val catAdaptiveInline = newPref(catCls).apply {
            setKey(this, "lp_cat_adaptive_inline")
            setOrder(this, 1)
            setVisible(this, l2capConnected && liveState?.ancMode == 4)
        }
        addPref(screen, catAdaptiveInline)
        ColorOsNativeSubpages.registerAdaptiveSlider(
            initialValue = liveState?.adaptiveStrength ?: 50,
            enabled = l2capConnected
        ) { v ->
            runCatching {
                ctx.sendColorOsControl(
                    android.content.Intent(ACTION_COLOROS_CONTROL)
                        .setPackage("me.kavishdevar.librepods")
                        .putExtra("mac", mac)
                        .putExtra("kind", "auto_anc_strength")
                        .putExtra("value", v)
                )
            }
        }
        val adaptiveSliderPref = newPref(prefCls).apply {
            setKey(this, "lp_pref_adaptive_strength")
            setTitle(this, loc("Adaptive Audio", "Adaptives Audio"))
            setPersistent(this, false)
            setIconSpaceReserved(this, false)
            setEnabled(this, l2capConnected)
            setOrder(this, 1)
        }
        addPref(catAdaptiveInline, adaptiveSliderPref)

        // 0b. Inline Off listening mode row directly below Noise Control modes when Off Listening Mode is enabled.
        val catNoiseOffInline = newPref(catCls).apply {
            setKey(this, "lp_cat_noise_off_inline")
            setOrder(this, 2)
            setVisible(this, l2capConnected && liveState?.allowOffMode == true)
        }
        addPref(screen, catNoiseOffInline)
        val noiseOffPref = newPref(switchCls).apply {
            setKey(this, "lp_pref_noise_off")
            setTitle(this, loc("Off", "Aus"))
            setSummary(
                this,
                loc(
                    "Turn off Noise Cancellation, Adaptive Audio, and Transparency.",
                    "Geräuschunterdrückung, Adaptives Audio und Transparenz ausschalten."
                )
            )
            setPersistent(this, false)
            setIconSpaceReserved(this, false)
            setChecked(this, liveState?.ancMode == 1)
            setEnabled(this, l2capConnected)
            setOrder(this, 1)
            setOnChange(this, cl) { enabled ->
                runCatching {
                    ctx.sendColorOsControl(
                        android.content.Intent(ACTION_COLOROS_CONTROL)
                            .setPackage("me.kavishdevar.librepods")
                            .putExtra("mac", mac)
                            .putExtra("kind", "anc")
                            .putExtra("value", if (enabled) 1 else 3)
                    )
                }
                true
            }
        }
        addPref(catNoiseOffInline, noiseOffPref)

        // Exact LibrePods section order inside native ColorOS 17 AirpodsSettingActivity:
        // 1. Hearing Health (Hearing Protection, Hearing Aid)
        val catHearing = newPref(catCls).apply {
            setKey(this, "lp_cat_hearing")
            setTitle(this, loc("Hearing Health", "Hörgesundheit"))
            setOrder(this, 780)
        }
        addPref(screen, catHearing)
        addJumpRow(catHearing, "lp_sub_hearing", 1, "Hearing Protection", "Gehörschutz", requiresL2cap = true) {
            openInPlaceSubpage("hearing_protection")
        }
        addJumpRow(catHearing, "lp_feat_ha", 2, "Hearing Aid", "Hörhilfe", requiresL2cap = true) {
            openInPlaceSubpage("hearing_aid")
        }

        // 2. Recorder & Heart Rate (100% native COUI in-place inside AirpodsSettingActivity)
        val catMediaHealth = newPref(catCls).apply {
            setKey(this, "lp_cat_media_health")
            setOrder(this, 790)
        }
        addPref(screen, catMediaHealth)
        addJumpRow(
            catMediaHealth, "lp_feat_rec", 1,
            "Recorder", "Aufnahme",
            "Use AirPods high-quality microphone to record audio.",
            "Hochwertiges AirPods-Mikrofon für Audioaufnahmen nutzen.",
            requiresL2cap = false
        ) { openInPlaceSubpage("recordings") }
        addJumpRow(catMediaHealth, "lp_feat_hr", 2, "Heart Rate", "Herzfrequenz", requiresL2cap = true) {
            openInPlaceSubpage("heart_rate")
        }

        // 3. Press and Hold AirPods & Call Controls
        val catPressCall = newPref(catCls).apply {
            setKey(this, "lp_cat_press_call")
            setTitle(this, loc("Press and Hold AirPods", "AirPods drücken & halten"))
            setOrder(this, 800)
        }
        addPref(screen, catPressCall)
        addJumpRow(catPressCall, "lp_sub_press_hold", 1, "Press & Hold", "Drücken & Halten", requiresL2cap = true) {
            openInPlaceSubpage("press_and_hold")
        }
        addJumpRow(catPressCall, "lp_sub_call_ctrl", 2, "Call Controls", "Anrufsteuerung", requiresL2cap = true) {
            openInPlaceSubpage("call_control")
        }
        addJumpRow(catPressCall, "lp_sub_camera_ctrl", 3, "Camera Control", "Kamera-Steuerung", requiresL2cap = true) {
            openInPlaceSubpage("camera_control")
        }

        // 4. Audio (Personalized Volume, Pause media during conversations, Loud Sound Reduction, Equalizer)
        val catAudioExtra = newPref(catCls).apply {
            setKey(this, "lp_cat_audio_extra")
            setTitle(this, loc("Audio", "Audio"))
            setOrder(this, 810)
        }
        addPref(screen, catAudioExtra)
        addSwitch(
            catAudioExtra, "lp_pref_adaptive_vol", 1,
            "Personalized Volume", "Personalisierte Lautstärke",
            "Adjusts the volume of media in response to your environment.",
            "Passt die Medienlautstärke an deine Umgebung an.",
            liveState?.adaptiveVolume == true, "adaptive_vol"
        )
        addSwitch(
            catAudioExtra, "lp_pref_ca_pause", 2,
            "Pause media during conversations", "Medien bei Gespräch pausieren",
            "Stops playback as soon as Conversation Awareness detects you talking, and resumes it when the conversation ends.",
            "Pausiert die Wiedergabe, sobald Konversationserkennung Sprache erkennt, und setzt sie danach fort.",
            liveState?.caPauseMusic == true, "ca_pause"
        )
        addSwitch(
            catAudioExtra, "lp_pref_loud_sound", 3,
            "Loud Sound Reduction", "Reduzierung lauter Töne",
            "Reduces your exposure to loud environmental noises in Transparency and Adaptive mode.",
            "Reduziert laute Umgebungsgeräusche im Transparenz- und Adaptiv-Modus.",
            liveState?.loudSoundReduction == true, "loud_sound"
        )
        addJumpRow(catAudioExtra, "lp_feat_eq", 4, "Equalizer", "Equalizer", requiresL2cap = true) {
            openInPlaceSubpage("equalizer")
        }

        // 5. Connection & Microphone (Connect automatically, Disconnect when not wearing, Microphone Mode, High quality two way audio)
        val catConnExtra = newPref(catCls).apply {
            setKey(this, "lp_cat_conn_extra")
            setOrder(this, 820)
        }
        addPref(screen, catConnExtra)
        addSwitch(
            catConnExtra, "lp_pref_smart_routing", 1,
            "Connect to this device automatically", "Automatisch mit diesem Gerät verbinden",
            "AirPods will try to connect to this device automatically.",
            "AirPods versuchen automatisch, sich mit diesem Gerät zu verbinden.",
            liveState?.smartRouting == true, "smart_routing",
            requiresL2cap = false
        )
        addSwitch(
            catConnExtra, "lp_pref_disconnect_not_wearing", 2,
            "Disconnect AirPods when not wearing", "AirPods trennen, wenn nicht getragen",
            "Disconnects audio after removing AirPods from your ears.",
            "Trennt die Audiowiedergabe nach dem Herausnehmen aus den Ohren.",
            liveState?.disconnectNotWearing == true, "disconnect_not_wearing",
            requiresL2cap = false
        )
        addJumpRow(catConnExtra, "lp_sub_mic", 3, "Microphone Mode", "Mikrofonmodus", requiresL2cap = true) {
            openInPlaceSubpage("microphone")
        }
        addSwitch(
            catConnExtra, "lp_pref_hq_two_way", 4,
            "High quality two way audio", "Hochwertiges Zwei-Wege-Audio",
            "VoIP without app hooks. Select Bluetooth and System Framework in Vector and reboot.",
            "VoIP ohne App-Hooks. In Vector Bluetooth und System Framework auswählen und neu starten.",
            liveState?.highQualityTwoWay == true, "high_quality_two_way",
            requiresL2cap = true
        )

        // 6. Sleep & Head Gestures
        val catSleepHead = newPref(catCls).apply {
            setKey(this, "lp_cat_sleep_head")
            setOrder(this, 830)
        }
        addPref(screen, catSleepHead)
        addSwitch(
            catSleepHead, "lp_pref_sleep_detect", 1,
            "Pause media when falling asleep", "Medien beim Einschlafen pausieren",
            null, null,
            liveState?.sleepDetection == true, "sleep_detect"
        )
        addJumpRow(catSleepHead, "lp_feat_ht", 2, "Head Gestures", "Kopfgesten", requiresL2cap = true) {
            openInPlaceSubpage("head_tracking")
        }

        // 7. Optimized Charge Limit, Accessibility (+ Customize Transparency), Off Listening Mode
        val catChargingAccess = newPref(catCls).apply {
            setKey(this, "lp_cat_charging_access")
            setOrder(this, 840)
        }
        addPref(screen, catChargingAccess)
        addSwitch(
            catChargingAccess, "lp_pref_opt_charging", 1,
            "Optimized Charge Limit", "Optimiertes Ladelimit",
            "Learns from your daily charging routine to preserve battery lifespan.",
            "Lernt aus deinem Ladeverhalten, um die Akkulebensdauer zu schonen.",
            liveState?.optimizedCharging == true, "opt_charging"
        )
        addSwitch(
            catChargingAccess, "lp_pref_case_sounds", 2,
            "Toggle Charging Case Sounds", "Ladecase-Töne umschalten",
            "Play sounds when your Charging Case starts charging or has low battery.",
            "Spielt Töne ab, wenn das Ladecase lädt oder der Akku schwach ist.",
            liveState?.caseChargingSounds != false, "case_sounds",
            requiresL2cap = false
        )
        runCatching {
            val findPref = frag.javaClass.getMethod("findPreference", CharSequence::class.java)
            findPref.invoke(frag, "lp_pref_case_sounds")?.let {
                setVisible(it, liveState?.findMySignedIn == true)
            }
        }
        if (liveState?.findMySignedIn == true) {
            sendControl("case_sounds_refresh", true)
        }
        addJumpRow(catChargingAccess, "lp_sub_access", 3, "Accessibility", "Bedienungshilfen", requiresL2cap = true) {
            openInPlaceSubpage("accessibility")
        }
        addJumpRow(
            catChargingAccess, "lp_feat_trans", 4,
            "Customize Transparency Mode", "Transparenzmodus anpassen",
            requiresL2cap = true
        ) { openInPlaceSubpage("transparency") }
        addSwitch(
            catChargingAccess, "lp_pref_allow_off", 5,
            "Off Listening Mode", "Hörmodus „Aus“",
            "Allow turning off all noise control modes.",
            "Erlaubt das vollständige Deaktivieren der Geräuschkontrolle.",
            liveState?.allowOffMode == true, "allow_off"
        )

        // 8. Find My & About & Version
        val catExtraTools = newPref(catCls).apply {
            setKey(this, "lp_cat_extra_tools")
            setOrder(this, 845)
        }
        addPref(screen, catExtraTools)
        addJumpRow(catExtraTools, "lp_feat_findmy", 1, "Find My", "Wo ist?", requiresL2cap = false) {
            openInPlaceSubpage("find_my")
        }
        addJumpRow(catExtraTools, "lp_sub_version", 2, "About & Version", "Info & Version", requiresL2cap = false) {
            openInPlaceSubpage("version_info")
        }

        // 3. Device volume sync card (uses ColorOS' native OplusBluetoothDevice.is/setAbsoluteVolumeOn)
        val catVol = newPref(catCls).apply {
            setKey(this, keyCatVolSync)
            setOrder(this, 850)
        }
        addPref(screen, catVol)

        val volSyncEnabled = device?.let { isAbsoluteVolumeOn(it) } ?: false
        val volSyncPref = newPref(switchCls).apply {
            setKey(this, keyVolSync)
            setTitle(this, loc("Device volume sync", "Gerätelautstärke synchronisieren"))
            setSummary(
                this,
                loc(
                    "Sync your Bluetooth device's volume with this device.",
                    "Lautstärke des Bluetooth-Geräts mit diesem Gerät synchronisieren."
                )
            )
            setPersistent(this, false)
            setIconSpaceReserved(this, false)
            setChecked(this, volSyncEnabled)
            setOrder(this, 1)
            setOnChange(this, cl) { enabled ->
                if (device != null) {
                    val ok = setAbsoluteVolumeOn(device, enabled)
                    if (ok) {
                        if (host.isSettingsSavedToastEnabled()) {
                            android.widget.Toast.makeText(
                                ctx.applicationContext,
                                "Settings saved",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        ctx.sendColorOsControl(
                            android.content.Intent(ACTION_COLOROS_CONTROL)
                                .setPackage("me.kavishdevar.librepods")
                                .putExtra("mac", mac)
                                .putExtra("kind", "volsync")
                                .putExtra("value", if (enabled) 1 else 0)
                        )
                    }
                }
                true
            }
        }
        addPref(catVol, volSyncPref)

        // 4. About (Model/Firmware) & Device MAC address card
        val catMac = newPref(catCls).apply {
            setKey(this, keyCatMac)
            setOrder(this, 860)
        }
        addPref(screen, catMac)

        val modelAndFw = listOfNotNull(
            liveState?.modelNumber?.takeIf { it.isNotBlank() },
            liveState?.firmwareVersion?.takeIf { it.isNotBlank() }?.let { "v$it" }
        ).joinToString(" • ")
        if (modelAndFw.isNotBlank()) {
            val aboutPref = newPref(prefCls).apply {
                setKey(this, "lp_pref_about")
                setTitle(this, loc("Model & Firmware", "Modell & Firmware"))
                setSummary(this, modelAndFw)
                setPersistent(this, false)
                setIconSpaceReserved(this, false)
                setOrder(this, 1)
            }
            addPref(catMac, aboutPref)
        }

        val macPref = newPref(prefCls).apply {
            setKey(this, keyMac)
            setTitle(this, loc("Device MAC address", "Geräte-MAC-Adresse"))
            setSummary(this, mac.uppercase())
            setPersistent(this, false)
            setIconSpaceReserved(this, false)
            setOrder(this, 2)
        }
        addPref(catMac, macPref)

        // 5. Move native Disconnect + add Unpair at the very bottom
        findPref.invoke(frag, "pref_airpods_bottom_disconnect_gap")?.let { setOrder(it, 940) }
        findPref.invoke(frag, "cat_airpods_disconnect")?.let { setOrder(it, 950) }

        val catUnpair = newPref(catCls).apply {
            setKey(this, keyCatUnpair)
            setOrder(this, 960)
        }
        addPref(screen, catUnpair)

        val unpairPref = newPref(prefCls).apply {
            setKey(this, keyUnpair)
            setTitle(this, loc("Unpair", "Entkoppeln"))
            setPersistent(this, false)
            setIconSpaceReserved(this, false)
            setOrder(this, 1)
            setOnClick(this, cl) {
                val act = runCatching { frag.javaClass.getMethod("getActivity").invoke(frag) as? Activity }.getOrNull()
                if (act != null && device != null) {
                    showUnpairDialog(act, device)
                }
            }
        }
        addPref(catUnpair, unpairPref)

        Log.i(TAG, "Injected native ColorOS Stufe 1 + Bluetooth preferences")
    }

    private fun oplusBluetoothDevice(device: BluetoothDevice): Any? = runCatching {
        val cls = Class.forName("android.bluetooth.OplusBluetoothDevice")
        cls.getConstructor(BluetoothDevice::class.java).newInstance(device)
    }.onFailure { Log.w(TAG, "OplusBluetoothDevice unavailable", it) }.getOrNull()

    private fun refreshVolSyncPref(frag: Any) {
        val findPref = findMethod(frag.javaClass, "findPreference", CharSequence::class.java) ?: return
        val pref = runCatching { findPref.invoke(frag, keyVolSync) }.getOrNull() ?: return
        val mac = host.active()?.state?.macAddress?.takeIf { it.isNotBlank() } ?: return
        val dev = runCatching<BluetoothDevice?> {
            android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(mac)
        }.getOrNull() ?: return
        val enabled = isAbsoluteVolumeOn(dev)
        setChecked(pref, enabled)
    }

    private fun isAbsoluteVolumeOn(device: BluetoothDevice): Boolean = runCatching {
        val oplusDev = oplusBluetoothDevice(device) ?: return false
        val m = oplusDev.javaClass.getMethod("isAbsoluteVolumeOn")
        m.invoke(oplusDev) as? Boolean ?: false
    }.onFailure { Log.w(TAG, "isAbsoluteVolumeOn failed", it) }.getOrDefault(false)

    private fun setAbsoluteVolumeOn(device: BluetoothDevice, enabled: Boolean): Boolean = runCatching {
        val oplusDev = oplusBluetoothDevice(device) ?: return false
        val m = oplusDev.javaClass.getMethod("setAbsoluteVolumeOn", java.lang.Boolean.TYPE)
        val ok = m.invoke(oplusDev, enabled) as? Boolean ?: false
        Log.i(TAG, "OplusBluetoothDevice.setAbsoluteVolumeOn($enabled) -> $ok")
        ok
    }.onFailure { Log.w(TAG, "setAbsoluteVolumeOn failed", it) }.getOrDefault(false)

    private fun showRenameDialog(activity: Activity, device: BluetoothDevice, titleView: TextView) {
        val current = runCatching { device.alias?.takeIf { !it.isNullOrBlank() } }.getOrNull()
            ?: runCatching { device.name }.getOrNull()
            ?: titleView.text?.toString()
            ?: "AirPods"
        val input = EditText(activity).apply {
            setText(current)
            setSelection(current.length)
            isSingleLine = true
        }
        val container = LinearLayout(activity).apply {
            val pad = (20 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        AlertDialog.Builder(activity)
            .setTitle(loc("Rename device", "Gerät umbenennen"))
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val updated = input.text?.toString()?.trim().orEmpty()
                if (updated.isEmpty()) return@setPositiveButton
                runCatching {
                    val m = BluetoothDevice::class.java.getMethod("setAlias", String::class.java)
                    m.invoke(device, updated)
                    titleView.text = updated
                    Log.i(TAG, "Renamed AirPods alias to $updated")
                    if (host.isSettingsSavedToastEnabled()) {
                        android.widget.Toast.makeText(
                            activity.applicationContext,
                            "Settings saved",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }.onFailure { Log.w(TAG, "Failed to rename device", it) }
            }
            .show()
    }

    private fun showUnpairDialog(activity: Activity, device: BluetoothDevice) {
        AlertDialog.Builder(activity)
            .setTitle(loc("Unpair device?", "Gerät entkoppeln?"))
            .setMessage(
                loc(
                    "Your phone will no longer be paired with this device.",
                    "Dein Gerät wird von diesen Kopfhörern entkoppelt."
                )
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(loc("Unpair", "Entkoppeln")) { _, _ ->
                runCatching {
                    val removeBond = BluetoothDevice::class.java.getMethod("removeBond")
                    removeBond.invoke(device)
                    Log.i(TAG, "Unpaired AirPods ${device.address}")
                    activity.finish()
                }.onFailure { Log.w(TAG, "Failed to unpair device", it) }
            }
            .show()
    }

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var cur: Class<*>? = cls
        while (cur != null) {
            runCatching { return cur.getDeclaredMethod(name, *params).apply { isAccessible = true } }
            cur = cur.superclass
        }
        return null
    }

    private fun addPref(group: Any, pref: Any) {
        val base = runCatching { host.loader.loadClass("androidx.preference.Preference") }.getOrNull() ?: return
        val m = findMethod(group.javaClass, "addPreference", base)
            ?: findMethod(group.javaClass, "W0", base)
        m?.invoke(group, pref)
    }

    private fun removePref(group: Any, pref: Any) {
        val base = runCatching { host.loader.loadClass("androidx.preference.Preference") }.getOrNull() ?: return
        val m = findMethod(group.javaClass, "removePreference", base)
            ?: findMethod(group.javaClass, "f1", base)
        m?.invoke(group, pref)
    }

    private fun setEnabled(pref: Any, enabled: Boolean) {
        val m = findMethod(pref.javaClass, "setEnabled", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "x0", java.lang.Boolean.TYPE)
        m?.invoke(pref, enabled)
    }

    private fun setVisible(pref: Any, visible: Boolean) {
        val m = findMethod(pref.javaClass, "setVisible", java.lang.Boolean.TYPE)
            ?: findMethod(pref.javaClass, "P0", java.lang.Boolean.TYPE)
        m?.invoke(pref, visible)
    }

    private fun isVisible(pref: Any): Boolean {
        val m = findMethod(pref.javaClass, "isVisible")
            ?: findMethod(pref.javaClass, "S")
        return runCatching { m?.invoke(pref) as? Boolean }.getOrNull() ?: true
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
                } else {
                    false
                }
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
                } else {
                    false
                }
            }
            setter.invoke(pref, proxy)
        }.onFailure { Log.w(TAG, "setOnChange failed", it) }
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
