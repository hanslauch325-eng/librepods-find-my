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

            // Forward In-ear detection toggle directly to LibrePods.
            fragCls.declaredMethods.firstOrNull { it.name == "setupWearDetectionPreference\$lambda\$4" }?.let { m ->
                host.module.hook(m).intercept { chain ->
                    val enabled = chain.args.getOrNull(2) as? Boolean
                    val frag = chain.args.firstOrNull()
                    val ctx = runCatching { frag?.let { getContext.invoke(it) as? Context } }.getOrNull()
                    if (enabled != null && ctx != null) {
                        broadcastControl(ctx, host.active()?.state?.macAddress.orEmpty(), "ear", if (enabled) 1 else 0)
                    }
                    chain.proceed()
                }
            }

            // Forward Conversation awareness toggle directly to LibrePods.
            fragCls.declaredMethods.firstOrNull { it.name == "setupConversationPreference\$lambda\$5" }?.let { m ->
                host.module.hook(m).intercept { chain ->
                    val enabled = chain.args.getOrNull(2) as? Boolean
                    val frag = chain.args.firstOrNull()
                    val ctx = runCatching { frag?.let { getContext.invoke(it) as? Context } }.getOrNull()
                    if (enabled != null && ctx != null) {
                        broadcastControl(ctx, host.active()?.state?.macAddress.orEmpty(), "ca", if (enabled) 1 else 0)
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
                            0x0010, 0x0020 -> broadcastControl(ctx, mac, "ca", if (value != 0) 1 else 0)
                            0x0800 -> broadcastControl(ctx, mac, "ear", if (value != 0) 1 else 0)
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
        }.onFailure { Log.d(TAG, "AirpodsDiscoveryActivity lifecycle hook unavailable", it) }

        // Native bottom popup: show only the clean device name and disable the 5s auto-dismiss timer
        // (dismissal is driven by lid-close, in-ear detection, or user tapping Done / outside).
        runCatching {
            val contentCls = host.loader.loadClass(
                "com.heytap.mydevices.plugin.airpods.ui.AirPodsDialogFragment\$AirPodsDialogContentFragment"
            )
            val titleField = contentCls.getDeclaredField("m").apply { isAccessible = true }
            val videoField = runCatching { contentCls.getDeclaredField("A").apply { isAccessible = true } }.getOrNull()
            val staticImageFields = listOf("B", "F", "e", "f", "g", "h").mapNotNull { name ->
                runCatching { contentCls.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            }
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
                        if (ctx != null && videoField != null) {
                            val origVideo = videoField.get(frag) as? android.view.View
                            val staticViews = staticImageFields.mapNotNull { it.get(frag) as? android.view.View }
                            attachLibrePodsRotationVideo(ctx, origVideo, staticViews)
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

    private fun attachLibrePodsRotationVideo(
        context: Context,
        origVideoView: android.view.View?,
        staticImageViews: List<android.view.View>
    ) {
        val anchor = origVideoView ?: staticImageViews.firstOrNull() ?: return
        // Walk up to the dialog content root so we can position TextureView by exact window coords.
        var root: android.view.ViewGroup = (anchor.parent as? android.view.ViewGroup) ?: return
        while (root.parent is android.view.ViewGroup && root.id != android.R.id.content) {
            val p = root.parent as android.view.ViewGroup
            if (p.javaClass.name.contains("ScrollView", ignoreCase = true)) break
            root = p
            if (root.javaClass.name.contains("FrameLayout") || root.javaClass.name.contains("ConstraintLayout")) {
                break
            }
        }
        if (root.findViewWithTag<android.view.View>("librepods_prox_video") != null) return

        val cacheFile = java.io.File(context.cacheDir, "librepods_coloros_popup_v3.mp4")
        runCatching {
            java.util.zip.ZipFile(host.module.moduleApplicationInfo.sourceDir).use { apk ->
                val entry = apk.getEntry("res/raw/coloros_airpods_popup_loop.mp4")
                    ?: apk.entries().asSequence().firstOrNull { it.name.endsWith("coloros_airpods_popup_loop.mp4") }
                    ?: apk.getEntry("res/raw/airpods_pro_2_prox_loop.mp4")
                    ?: return
                if (!cacheFile.exists() || cacheFile.length() == 0L || (entry.size > 0L && cacheFile.length() != entry.size)) {
                    apk.getInputStream(entry).use { input ->
                        cacheFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "Could not extract ColorOS popup video", it)
            return
        }
        if (!cacheFile.exists() || cacheFile.length() == 0L) return

        val density = context.resources.displayMetrics.density
        val targetHeightPx = (176f * density).toInt()
        val targetWidthPx = (312f * density).toInt()

        val textureView = android.view.TextureView(context).apply {
            tag = "librepods_prox_video"
            isOpaque = false
            alpha = 0f
            layoutParams = android.view.ViewGroup.LayoutParams(targetWidthPx, targetHeightPx)
            surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                private var player: android.media.MediaPlayer? = null

                override fun onSurfaceTextureAvailable(
                    st: android.graphics.SurfaceTexture,
                    width: Int,
                    height: Int
                ) {
                    runCatching {
                        val surface = android.view.Surface(st)
                        player = android.media.MediaPlayer().apply {
                            setDataSource(cacheFile.absolutePath)
                            setSurface(surface)
                            isLooping = true
                            setOnPreparedListener { mp ->
                                val vw = mp.videoWidth.toFloat()
                                val vh = mp.videoHeight.toFloat()
                                if (vw > 0f && vh > 0f && width > 0 && height > 0) {
                                    val viewRatio = width.toFloat() / height.toFloat()
                                    val videoRatio = vw / vh
                                    val matrix = android.graphics.Matrix()
                                    val scaleX = if (videoRatio > viewRatio) 1f else videoRatio / viewRatio
                                    val scaleY = if (videoRatio > viewRatio) viewRatio / videoRatio else 1f
                                    matrix.setScale(scaleX, scaleY, width / 2f, height / 2f)
                                    setTransform(matrix)
                                }
                                mp.setVolume(0f, 0f)
                                mp.start()
                                alpha = 1f
                                origVideoView?.visibility = android.view.View.INVISIBLE
                                staticImageViews.forEach { it.visibility = android.view.View.INVISIBLE }
                            }
                            prepareAsync()
                        }
                    }.onFailure { Log.w(TAG, "Rotation video playback failed", it) }
                }

                override fun onSurfaceTextureSizeChanged(
                    st: android.graphics.SurfaceTexture,
                    w: Int,
                    h: Int
                ) = Unit

                override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                    runCatching { player?.release() }
                    player = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {
                    val mp = player ?: return
                    if (mp.isPlaying && mp.duration > 0 && mp.currentPosition >= mp.duration - 60) {
                        mp.seekTo(0)
                    }
                }
            }
        }

        // Position directly over the union bounding box of the static buds/case ImageViews.
        fun alignOverStaticArtwork() {
            val rootLoc = IntArray(2)
            root.getLocationInWindow(rootLoc)
            var minL = Int.MAX_VALUE
            var minT = Int.MAX_VALUE
            var maxR = Int.MIN_VALUE
            var maxB = Int.MIN_VALUE
            val loc = IntArray(2)
            for (v in staticImageViews) {
                if (v.width > 0 && v.height > 0) {
                    v.getLocationInWindow(loc)
                    val l = loc[0] - rootLoc[0]
                    val t = loc[1] - rootLoc[1]
                    if (l < minL) minL = l
                    if (t < minT) minT = t
                    if (l + v.width > maxR) maxR = l + v.width
                    if (t + v.height > maxB) maxB = t + v.height
                }
            }
            if (maxR > minL && maxB > minT) {
                val centerX = (minL + maxR) / 2f
                val centerY = (minT + maxB) / 2f
                textureView.x = centerX - targetWidthPx / 2f
                textureView.y = centerY - targetHeightPx / 2f
            } else if (root.width > 0) {
                textureView.x = (root.width - targetWidthPx) / 2f
                textureView.y = 28f * density
            }
        }

        root.addView(textureView)
        root.post { alignOverStaticArtwork() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> alignOverStaticArtwork() }
        Log.i(TAG, "Attached LibrePods 3D rotation video aligned over static artwork")
    }

    private fun broadcastControl(context: Context, mac: String, kind: String, value: Int) {
        runCatching {
            context.sendBroadcast(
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
