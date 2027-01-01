// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.util.Log

/** Open the native AirPods page only for known, bonded devices. */
internal class ColorOsPanel(private val host: ColorOsHost) {
    // The settings activity checks the address again before initializing its view model.
    fun installRecognition() {
        installMyDevicesClick()
        installSpatialAudioRedirect()
        host.nativePrefs = ColorOsNativeBluetoothPrefs(host).apply { install() }
        ColorOsPoster(host).install()
        runCatching {
            val check = host.loader.loadClass("aa.b2\$a").getDeclaredMethod("e", String::class.java)
            if (check.returnType != java.lang.Boolean.TYPE) return
            host.module.hook(check).intercept { chain ->
                val original = chain.proceed()
                if (original == false && runCatching {
                        host.matchesPods(chain.args.firstOrNull() as? String)
                    }.getOrDefault(false)) true else original
            }
        }.onFailure { Log.d(TAG, "AirPods detail check unavailable", it) }
    }

    /** Wire native AirpodsSettingActivity / ViewModel / PreferencesFragment directly to LibrePods. */
    private fun installSpatialAudioRedirect() {
        runCatching {
            val fragCls = host.loader.loadClass("com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingPreferencesFragment")
            val getContext = fragCls.getMethod("getContext")
            val findPref = fragCls.getMethod("findPreference", CharSequence::class.java)

            // Keep Spatial Audio, In-ear detection, and Conversation awareness visible.
            for (visMethod in listOf("setSpatialSectionVisible", "setWearDetectionVisible", "setConversationVisible")) {
                runCatching {
                    val m = fragCls.getDeclaredMethod(visMethod, java.lang.Boolean.TYPE)
                    host.module.hook(m).intercept { chain ->
                        chain.proceed(arrayOf(true))
                    }
                }
            }

            // Intercept click BEFORE PersonalizedSpatialAudioActivity launches, so it never resets Head tracking to Fixed.
            val clickMethod = fragCls.declaredMethods.firstOrNull {
                it.name == "setupSpatialPreference\$lambda\$3" && it.returnType == java.lang.Boolean.TYPE
            }
            if (clickMethod != null) {
                host.module.hook(clickMethod).intercept { chain ->
                    val frag = chain.args.firstOrNull()
                    val ctx = runCatching { frag?.let { getContext.invoke(it) as? Context } }.getOrNull()
                    if (ctx != null && runCatching {
                            ctx.startActivity(Intent("oplus.intent.action.settings.SPATIAL_AUDIO_MAIN"))
                            Log.i(TAG, "Opened SPATIAL_AUDIO_MAIN directly from AirpodsSettingPreferencesFragment")
                            true
                        }.getOrDefault(false)
                    ) {
                        true
                    } else {
                        chain.proceed()
                    }
                }
            }

            // Forward In-ear detection toggle directly to LibrePods (ignore redundant init syncs).
            fragCls.declaredMethods.firstOrNull { it.name == "setupWearDetectionPreference\$lambda\$4" }?.let { m ->
                host.module.hook(m).intercept { chain ->
                    val enabled = chain.args.getOrNull(2) as? Boolean
                    val frag = chain.args.firstOrNull()
                    val ctx = runCatching { frag?.let { getContext.invoke(it) as? Context } }.getOrNull()
                    val live = host.active()?.state
                    if (enabled != null && ctx != null && live != null && enabled != live.earDetection) {
                        broadcastControl(ctx, live.macAddress, "ear", if (enabled) 1 else 0)
                    }
                    chain.proceed()
                }
            }

            // Forward Conversation awareness toggle directly to LibrePods (ignore redundant init syncs).
            fragCls.declaredMethods.firstOrNull { it.name == "setupConversationPreference\$lambda\$5" }?.let { m ->
                host.module.hook(m).intercept { chain ->
                    val enabled = chain.args.getOrNull(2) as? Boolean
                    val frag = chain.args.firstOrNull()
                    val ctx = runCatching { frag?.let { getContext.invoke(it) as? Context } }.getOrNull()
                    val live = host.active()?.state
                    if (enabled != null && ctx != null && live != null && enabled != live.conversationAwareness) {
                        broadcastControl(ctx, live.macAddress, "ca", if (enabled) 1 else 0)
                    }
                    chain.proceed()
                }
            }

            val updateSummary = fragCls.getDeclaredMethod("updateSpatialSummary", Int::class.javaPrimitiveType)
            host.module.hook(updateSummary).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val frag = chain.thisObject ?: return@runCatching
                    val ctx = getContext.invoke(frag) as? Context ?: return@runCatching
                    val mac = (ctx as? android.app.Activity)?.intent?.getStringExtra("address")
                        ?: host.active()?.state?.macAddress
                    val isGerman = java.util.Locale.getDefault().language.equals("de", ignoreCase = true)
                    val inventory = runCatching {
                        android.provider.Settings.Secure.getString(ctx.contentResolver, "audio_device_inventory")
                    }.getOrNull()
                    val label = if (!inventory.isNullOrBlank()) {
                        val entries = inventory.split('|').map { it.split(',') }.filter { it.size >= 5 }
                        val matched = if (!mac.isNullOrBlank()) {
                            entries.firstOrNull { (it[0] == "8" || it[0] == "26") && it[1].equals(mac, ignoreCase = true) }
                        } else {
                            entries.firstOrNull { (it[0] == "8" || it[0] == "26") && it[2] == "1" }
                        }
                        if (matched != null) {
                            val spatialOn = matched[2] == "1"
                            val headTrackingOn = matched[4] == "1"
                            when {
                                !spatialOn -> if (isGerman) "Aus" else "Off"
                                headTrackingOn -> if (isGerman) "Kopf-Tracking" else "Head tracking"
                                else -> if (isGerman) "Fixiert" else "Fixed"
                            }
                        } else null
                    } else null
                    val finalLabel = label ?: run {
                        val audio = ctx.getSystemService(android.media.AudioManager::class.java) ?: return@runCatching
                        val holoOn = runCatching {
                            android.provider.Settings.Secure.getInt(ctx.contentResolver, "holo_audio_switch", 0) == 1
                        }.getOrDefault(false)
                        if (!audio.spatializer.isEnabled && !holoOn) return@runCatching
                        if (isGerman) "Fixiert" else "Fixed"
                    }
                    val pref = findPref.invoke(frag, "pref_airpods_spatial_audio") ?: return@runCatching
                    val setAssign = pref.javaClass.getMethod("Z0", CharSequence::class.java)
                    setAssign.invoke(pref, finalLabel)
                }.onFailure { Log.w(TAG, "Could not update spatial audio summary", it) }
                result
            }
        }.onFailure { Log.d(TAG, "AirpodsSettingPreferencesFragment spatial hooks unavailable", it) }

        // Replace Off with native Adaptive and handle Noise Control clicks directly in AirpodsSettingActivity.
        runCatching {
            val actCls = host.loader.loadClass("com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingActivity")
            val updateItems = actCls.getDeclaredMethod("updateNoiseSelectorItems")
            val fAnc = actCls.getDeclaredField("supportsNoiseCancellation").apply { isAccessible = true }
            val fAdaptive = actCls.getDeclaredField("supportsAdaptiveNoise").apply { isAccessible = true }
            val fTrans = actCls.getDeclaredField("supportsTransparencyMode").apply { isAccessible = true }
            val fOff = actCls.getDeclaredField("supportsNoiseOff").apply { isAccessible = true }
            host.module.hook(updateItems).intercept { chain ->
                chain.thisObject?.let { act ->
                    runCatching {
                        fAnc.setBoolean(act, true)
                        fAdaptive.setBoolean(act, true)
                        fTrans.setBoolean(act, true)
                        fOff.setBoolean(act, false)
                    }
                }
                chain.proceed()
            }

            val onClick = actCls.getDeclaredMethod("onNoiseControlClick", Int::class.javaPrimitiveType)
            val updateFeature = runCatching {
                actCls.getDeclaredMethod("updateCurrentFeature", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            }.getOrNull()
            host.module.hook(onClick).intercept { chain ->
                val act = chain.thisObject as? android.app.Activity
                val mode = chain.args.firstOrNull() as? Int
                if (act != null && mode != null && mode in 1..4) {
                    val mac = act.intent?.getStringExtra("address")
                        ?: host.active()?.state?.macAddress.orEmpty()
                    broadcastControl(act, mac, "anc", mode)
                    runCatching { updateFeature?.let { host.module.getInvoker(it).invoke(act, mode) } }
                }
                chain.proceed()
            }
        }.onFailure { Log.d(TAG, "AirpodsSettingActivity noise selector hook unavailable", it) }

        // Hook AirpodsSettingViewModel so Noise Control buttons always work and forward to LibrePods.
        runCatching {
            val vmCls = host.loader.loadClass("com.heytap.mydevices.plugin.airpods.ui.viewmodel.AirpodsSettingViewModel")
            val getDev = runCatching { vmCls.getDeclaredMethod("getBluetoothDevice").apply { isAccessible = true } }.getOrNull()

            runCatching {
                val canChange = vmCls.getDeclaredMethod("isCanAirpodsForChangeNoiseMode")
                if (canChange.returnType == java.lang.Boolean.TYPE) {
                    host.module.hook(canChange).intercept { true }
                }
            }

            runCatching {
                val setFeat = vmCls.getDeclaredMethod(
                    "setExtendFeatureStatus",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                host.module.hook(setFeat).intercept { chain ->
                    val feature = chain.args.getOrNull(0) as? Int
                    val value = chain.args.getOrNull(1) as? Int
                    val mac = runCatching {
                        val dev = getDev?.invoke(chain.thisObject) as? android.bluetooth.BluetoothDevice
                        dev?.address
                    }.getOrNull() ?: host.active()?.state?.macAddress.orEmpty()
                    val ctx = runCatching {
                        Class.forName("android.app.ActivityThread")
                            .getMethod("currentApplication")
                            .invoke(null) as Context
                    }.getOrNull()
                    if (ctx != null && feature != null && value != null) {
                        when (feature) {
                            0x0004 -> broadcastControl(ctx, mac, "anc", value)
                            0x0010, 0x0020 -> broadcastControl(ctx, mac, "ca", if (value == 1) 1 else 0)
                            0x0800 -> broadcastControl(ctx, mac, "ear", if (value == 1) 1 else 0)
                        }
                    }
                    chain.proceed()
                    true
                }
            }
        }.onFailure { Log.d(TAG, "AirpodsSettingViewModel hooks unavailable", it) }

        // Track active AirpodsDiscoveryActivity so LibrePods can dismiss it on lid-close / in-ear
        // and suppress duplicate, landscape, or unsolicited ColorOS popups racing with LibrePods.
        runCatching {
            val discCls = host.loader.loadClass(
                "com.heytap.mydevices.plugin.airpods.ui.AirpodsDiscoveryActivity"
            )
            val onCreate = discCls.getDeclaredMethod("onCreate", android.os.Bundle::class.java)
            host.module.hook(onCreate).intercept { chain ->
                val act = chain.thisObject as? android.app.Activity
                val now = System.currentTimeMillis()
                val existing = host.activeDiscoveryActivity?.get()
                val existingAlive = existing != null && existing !== act && !existing.isFinishing && !existing.isDestroyed
                val fromLibrePods = act?.intent?.getBooleanExtra("lp_origin", false) == true
                val intentMac = runCatching {
                    @Suppress("DEPRECATION")
                    (act?.intent?.getParcelableExtra<android.bluetooth.BluetoothDevice>("bluetooth_device"))?.address
                        ?: act?.intent?.getStringExtra("address")
                        ?: act?.intent?.getStringExtra("device_mac")
                }.getOrNull()
                val inLandscape = act != null && isDisplayLandscape(act)
                val suppressUnsolicited = !fromLibrePods &&
                    host.isEnabled() &&
                    (if (intentMac != null) host.matchesPods(intentMac) else host.hasKnownPods())
                val suppressDuplicate = existingAlive ||
                    (now - host.lastDiscoveryShownAt in 0L..8_000L) ||
                    (now - host.lastDiscoveryClosedAt in 0L..3_000L)
                val shouldSuppress = inLandscape || suppressUnsolicited || suppressDuplicate
                if (shouldSuppress && act != null) {
                    // Finish immediately and suppress window transition so no second popup flashes.
                    val res = chain.proceed()
                    Log.i(
                        TAG,
                        "Suppressed AirpodsDiscoveryActivity (lp=$fromLibrePods, land=$inLandscape, dup=$suppressDuplicate, unsol=$suppressUnsolicited)"
                    )
                    runCatching {
                        act.javaClass.getDeclaredMethod("dismissDialog").apply { isAccessible = true }.invoke(act)
                    }
                    act.finish()
                    @Suppress("DEPRECATION")
                    runCatching { act.overridePendingTransition(0, 0) }
                    return@intercept res
                }
                val res = chain.proceed()
                if (act != null) {
                    host.lastDiscoveryShownAt = now
                    host.activeDiscoveryActivity = java.lang.ref.WeakReference(act)
                }
                res
            }
            runCatching {
                val onNewIntent = discCls.getDeclaredMethod("onNewIntent", android.content.Intent::class.java)
                host.module.hook(onNewIntent).intercept { chain ->
                    val act = chain.thisObject as? android.app.Activity
                    val inLandscape = act != null && isDisplayLandscape(act)
                    if (inLandscape && act != null) {
                        Log.i(TAG, "Closing AirpodsDiscoveryActivity onNewIntent in landscape")
                        act.finish()
                        return@intercept null
                    }
                    if (act != null && host.activeDiscoveryActivity?.get() === act && !act.isFinishing && !act.isDestroyed) {
                        Log.d(TAG, "Absorbing duplicate onNewIntent on already-visible AirpodsDiscoveryActivity")
                        return@intercept null
                    }
                    chain.proceed()
                }
            }
            val onDestroy = discCls.getDeclaredMethod("onDestroy")
            host.module.hook(onDestroy).intercept { chain ->
                val act = chain.thisObject as? android.app.Activity
                if (host.activeDiscoveryActivity?.get() === act) {
                    host.activeDiscoveryActivity = null
                }
                chain.proceed()
            }

            // Allow swiping down on the native ColorOS AirPods bottom popup to dismiss it smoothly.
            runCatching {
                val dispatchTouch = android.app.Activity::class.java.getDeclaredMethod(
                    "dispatchTouchEvent",
                    android.view.MotionEvent::class.java
                )
                var downX = 0f
                var downY = 0f
                var downTime = 0L
                var dragging = false
                host.module.hook(dispatchTouch).intercept { chain ->
                    val act = chain.thisObject as? android.app.Activity
                    val ev = chain.args.firstOrNull() as? android.view.MotionEvent
                    if (act == null || ev == null || !discCls.isInstance(act)) {
                        return@intercept chain.proceed()
                    }
                    val density = act.resources.displayMetrics.density
                    val slop = android.view.ViewConfiguration.get(act).scaledTouchSlop.toFloat()
                    val dismissThreshold = 72f * density
                    val contentView = act.window?.decorView?.findViewById<android.view.View>(android.R.id.content)
                    when (ev.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            downX = ev.rawX
                            downY = ev.rawY
                            downTime = ev.eventTime
                            dragging = false
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val dx = ev.rawX - downX
                            val dy = ev.rawY - downY
                            if (!dragging && dy > slop && dy > kotlin.math.abs(dx) * 1.25f) {
                                dragging = true
                            }
                            if (dragging && contentView != null) {
                                contentView.translationY = dy.coerceAtLeast(0f)
                                return@intercept true
                            }
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                            if (dragging) {
                                val dy = (ev.rawY - downY).coerceAtLeast(0f)
                                val dtSec = ((ev.eventTime - downTime).coerceAtLeast(1L)) / 1000f
                                val velocity = dy / dtSec
                                dragging = false
                                val shouldDismiss = ev.actionMasked == android.view.MotionEvent.ACTION_UP &&
                                    (dy >= dismissThreshold || (dy >= 32f * density && velocity >= 700f * density))
                                if (shouldDismiss) {
                                    host.lastDiscoveryClosedAt = System.currentTimeMillis()
                                    if (contentView != null) {
                                        contentView.animate()
                                            .translationY(contentView.height.toFloat().coerceAtLeast(400f))
                                            .setDuration(140L)
                                            .withEndAction {
                                                runCatching {
                                                    act.javaClass.getDeclaredMethod("dismissDialog")
                                                        .apply { isAccessible = true }.invoke(act)
                                                }
                                                act.finish()
                                            }
                                            .start()
                                    } else {
                                        runCatching {
                                            act.javaClass.getDeclaredMethod("dismissDialog")
                                                .apply { isAccessible = true }.invoke(act)
                                        }
                                        act.finish()
                                    }
                                } else {
                                    contentView?.animate()?.translationY(0f)?.setDuration(180L)?.start()
                                }
                                return@intercept true
                            }
                        }
                    }
                    chain.proceed()
                }
            }.onFailure { Log.d(TAG, "AirpodsDiscoveryActivity swipe-to-dismiss hook unavailable", it) }
        }.onFailure { Log.d(TAG, "AirpodsDiscoveryActivity lifecycle hook unavailable", it) }

        // Native bottom popup: show only the clean device name and disable the 5s auto-dismiss timer
        // (dismissal is driven by lid-close, in-ear detection, or user tapping Done / outside).
        runCatching {
            val contentCls = host.loader.loadClass(
                "com.heytap.mydevices.plugin.airpods.ui.AirPodsDialogFragment\$AirPodsDialogContentFragment"
            )
            val titleField = contentCls.getDeclaredField("m").apply { isAccessible = true }
            val getVm = contentCls.getDeclaredMethod("getViewModel").apply { isAccessible = true }
            val getCtx = contentCls.getMethod("getContext")
            for (methodName in listOf("Q", "N")) {
                val method = contentCls.declaredMethods.firstOrNull {
                    it.name == methodName && it.parameterCount == 0
                } ?: continue
                host.module.hook(method).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val frag = chain.thisObject ?: return@runCatching
                        val tv = titleField.get(frag) as? android.widget.TextView
                        val ctx = getCtx.invoke(frag) as? Context
                        val vm = getVm.invoke(frag)
                        val name = host.active()?.state?.deviceName?.takeIf { it.isNotBlank() }
                            ?: (if (ctx != null && vm != null) {
                                vm.javaClass.getMethod("getDeviceName", Context::class.java)
                                    .invoke(vm, ctx) as? String
                            } else null)
                        if (tv != null && !name.isNullOrBlank()) {
                            tv.text = name
                        }
                    }
                    res
                }
            }
            val autoDismiss = contentCls.declaredMethods.firstOrNull {
                it.name == "j0" && it.parameterTypes.singleOrNull() == java.lang.Long.TYPE
            }
            if (autoDismiss != null) {
                host.module.hook(autoDismiss).intercept { chain ->
                    val delayMs = (chain.args.firstOrNull() as? Long) ?: 0L
                    if (delayMs in 1L..10_000L) null else chain.proceed()
                }
            }
        }.onFailure { Log.d(TAG, "AirPodsDialogContentFragment hooks unavailable", it) }
    }

    private fun broadcastControl(context: Context, mac: String, kind: String, value: Int) {
        runCatching {
            context.sendColorOsControl(
                Intent(ACTION_COLOROS_CONTROL)
                    .setPackage("me.kavishdevar.librepods")
                    .putExtra("mac", mac)
                    .putExtra("kind", kind)
                    .putExtra("value", value)
            )
            Log.i(TAG, "MyDevices forwarded $kind=$value to LibrePods")
        }.onFailure { Log.w(TAG, "Could not forward $kind from MyDevices", it) }
    }

    private fun open(context: Context, mac: String?, allowFallback: Boolean = true): Boolean = runCatching {
        val target = airPodsSettings(context, mac ?: return false, allowFallback) ?: return false
        context.startActivity(target)
        Log.i(TAG, "Opened AirPods settings (${target.component?.packageName}) from ${host.pkg}")
        true
    }.onFailure { Log.w(TAG, "Using original device page", it) }.getOrDefault(false)

    private fun installMyDevicesClick() {
        runCatching {
            val device = host.loader.loadClass("com.oplus.mydevices.domain.ports.device.IDevice")
            val address = device.getMethod("getMacAddress")
            val method = host.loader.loadClass("aa.CX").declaredMethods.single {
                it.name == "n" && it.returnType == Void.TYPE && it.parameterCount == 5 &&
                    it.parameterTypes[0] == Context::class.java && it.parameterTypes[1] == device
            }
            host.module.hook(method).intercept { chain ->
                val context = chain.args[0] as? Context
                val mac = runCatching { address.invoke(chain.args[1]) as? String }.getOrNull()
                if (context != null && open(context, mac)) null else chain.proceed()
            }
        }.onFailure { Log.d(TAG, "MyDevices card handler unavailable", it) }
    }

    private fun installBluetoothClicks() {
        runCatching {
            val pref = host.loader.loadClass("com.android.settings.bluetooth.BluetoothDevicePreference")
            val context = pref.getMethod("getContext")
            val cached = pref.getMethod("getCachedDevice")
            val device = cached.returnType.getMethod("getDevice")
            for (method in pref.declaredMethods) {
                if (method.returnType != Void.TYPE) continue
                val row = method.name == "onClicked" && method.parameterCount == 0
                val gear = method.name == "onClick" &&
                    method.parameterTypes.singleOrNull() == android.view.View::class.java
                if (!row && !gear) continue
                host.module.hook(method).intercept { chain ->
                    val opened = runCatching {
                        val item = cached.invoke(chain.thisObject)
                        val pods = device.invoke(item) as android.bluetooth.BluetoothDevice
                        open(context.invoke(chain.thisObject) as Context, pods.address, allowFallback = true)
                    }.getOrDefault(false)
                    if (opened) null else chain.proceed()
                }
            }
        }.onFailure { Log.d(TAG, "Bluetooth device clicks unavailable", it) }
    }

    private fun installForceAirPodsSupport() {
        // ColorOS 17 WirelessSettings FeatureOption.isSupportAirPods() (reads persist.bluetooth.airpods_support).
        // Returning true enables native L/R/Case battery display in Bluetooth settings and Quick Settings.
        for ((clsName, methodName) in listOf(
            "com.oplus.wirelesssettings.k" to "D",
            "com.oplus.wirelesssettings.utils.FeatureOption" to "isSupportAirPods"
        )) {
            runCatching {
                val cls = host.loader.loadClass(clsName)
                val method = cls.getDeclaredMethod(methodName)
                if (method.returnType != java.lang.Boolean.TYPE) return@runCatching
                host.module.hook(method).intercept { chain ->
                    if (host.isEnabled()) true else chain.proceed()
                }
                Log.i(TAG, "Hooked $clsName.$methodName() -> native ColorOS AirPods support enabled in ${host.pkg}")
            }.onFailure { Log.d(TAG, "$clsName.$methodName unavailable in ${host.pkg}") }
        }

        // Ensure CachedBluetoothDevice.isTotallySupportAirPods(Context) returns true for LibrePods-managed AirPods,
        // routing natively to CN My Devices when installed or cleanly to our ColorOsAirPodsSettingsActivity fallback.
        runCatching {
            val cachedCls = host.loader.loadClass("com.android.settingslib.bluetooth.CachedBluetoothDevice")
            val getDevice = cachedCls.getMethod("getDevice")
            val method = cachedCls.getDeclaredMethod("isTotallySupportAirPods", Context::class.java)
            if (method.returnType != java.lang.Boolean.TYPE) return@runCatching
            host.module.hook(method).intercept { chain ->
                val original = chain.proceed()
                if (!host.isEnabled()) return@intercept original
                val mac = runCatching {
                    (getDevice.invoke(chain.thisObject) as? android.bluetooth.BluetoothDevice)?.address
                }.getOrNull()
                if (mac != null && host.matchesPods(mac)) true else original
            }
            Log.i(TAG, "Hooked CachedBluetoothDevice.isTotallySupportAirPods in ${host.pkg}")
        }.onFailure { Log.d(TAG, "CachedBluetoothDevice.isTotallySupportAirPods unavailable in ${host.pkg}") }
    }

    fun install() {
        installForceAirPodsSupport()
        installBluetoothClicks()
        runCatching {
            val launch = host.loader.loadClass("com.oplus.wirelesssettings.utils.f")
                .getDeclaredMethod("V", Context::class.java, Intent::class.java)
            host.module.hook(launch).intercept { chain ->
                val context = chain.args[0] as? Context
                val intent = chain.args[1] as? Intent
                val target = if (context == null || intent == null) null else runCatching {
                    if (intent.action == "com.oplus.mydevices.ACTION_DEVICE_DETAILED_PANEL" ||
                        intent.action == "com.oplus.mydevices.AIRPODS_SETTING"
                    ) {
                        val mac = intent.getStringExtra("device_mac_info")
                            ?: intent.getStringExtra("address")
                        mac?.let { airPodsSettings(context, it) }
                    } else null
                }.onFailure { Log.w(TAG, "AirPods settings unavailable", it) }.getOrNull()
                if (target == null) chain.proceed()
                else {
                    Log.i(TAG, "Opening AirPods settings (${target.component?.packageName})")
                    chain.proceed(arrayOf(context, target))
                }
            }
        }.onFailure { Log.d(TAG, "No matching WirelessSettings launcher", it) }
    }

    private fun airPodsSettings(context: Context, mac: String, allowFallback: Boolean = true): Intent? {
        if (!host.matchesPods(mac)) return null
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        val device = adapter.bondedDevices.firstOrNull { it.address.equals(mac, true) } ?: return null
        val nativeTarget = Intent("com.oplus.mydevices.AIRPODS_SETTING")
            .setClassName(MY_DEVICES, "com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingMiddleActivity")
            .putExtra("address", device.address)
            .putExtra("device", device)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (nativeTarget.resolveActivityInfo(context.packageManager, 0)?.exported == true) {
            return nativeTarget
        }
        if (!allowFallback) return null
        return Intent("com.oplus.mydevices.AIRPODS_SETTING")
            .setClassName(
                "me.kavishdevar.librepods",
                "me.kavishdevar.librepods.presentation.activities.ColorOsAirPodsSettingsActivity"
            )
            .putExtra("address", device.address)
            .apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            .takeIf { it.resolveActivityInfo(context.packageManager, 0)?.exported == true }
    }
}
