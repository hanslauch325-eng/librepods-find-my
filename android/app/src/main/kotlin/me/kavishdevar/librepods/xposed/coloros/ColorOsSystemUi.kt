// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.util.Log
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * ColorOS 17 SystemUI hooks:
 * 1. Expanded Volume Slider detail tiles:
 *    - NoiseReductionDetailTile -> cycles ANC -> Adaptive -> Transparency
 *    - SpatialAudioDetailTile   -> repurposed as Conversation Awareness On/Off toggle
 * 2. Lockscreen / QS Bluetooth device widget battery percentage:
 *    - CachedBluetoothDevice.getBatteryLevel() & BluetoothDevice.getBatteryLevel()
 */
internal class ColorOsSystemUi(private val host: ColorOsHost) {
    private val noiseTiles = mutableListOf<WeakReference<Any>>()
    private val caTiles = mutableListOf<WeakReference<Any>>()
    @Volatile private var optimisticAnc: Int? = null
    @Volatile private var optimisticAncAt = 0L
    @Volatile private var optimisticCa: Boolean? = null
    @Volatile private var optimisticCaAt = 0L

    fun install() {
        installEarphoneController()
        installSecondaryLabelOverride()
        installNoiseTile()
        installConversationAwarenessTile()
    }

    private fun installSecondaryLabelOverride() {
        runCatching {
            val baseCls = host.loader.loadClass(
                "com.oplus.systemui.qs.slider.detail.tile.QsDetailTileImpl"
            )
            for (m in baseCls.declaredMethods.filter { it.name == "getSecondaryLabel" }) {
                host.module.hook(m).intercept { chain ->
                    val podState = activeConnected() ?: return@intercept chain.proceed()
                    val tileName = chain.thisObject?.javaClass?.simpleName ?: return@intercept chain.proceed()
                    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
                    when (tileName) {
                        "NoiseReductionDetailTile" -> when (currentAnc(podState)) {
                0 -> "—"
                            1 -> if (isDe) "Aus" else "Off"
                            4 -> if (isDe) "Adaptiv" else "Adaptive"
                            3 -> if (isDe) "Transparenz" else "Transparency"
                            else -> if (isDe) "Geräuschunterdr." else "Noise Canceling"
                        }
                        "SpatialAudioDetailTile" -> if (currentCa(podState)) {
                            if (isDe) "Ein" else "On"
                        } else {
                            if (isDe) "Aus" else "Off"
                        }
                        else -> chain.proceed()
                    }
                }
            }
        }.onFailure { Log.d(TAG, "QsDetailTileImpl.getSecondaryLabel unavailable", it) }
    }

    fun onLiveStateUpdated() {
        refreshTiles(noiseTiles)
        refreshTiles(caTiles)
    }

    private fun currentAnc(state: ColorOsPodsState): Int {
        val opt = optimisticAnc
        val mode = if (opt != null && System.currentTimeMillis() - optimisticAncAt < 3_000L) opt else state.ancMode
        return if (mode == 1 && !state.allowOffMode) 0 else mode
    }

    private fun currentCa(state: ColorOsPodsState): Boolean {
        val opt = optimisticCa
        if (opt != null && System.currentTimeMillis() - optimisticCaAt < 3_000L) return opt
        return state.conversationAwareness
    }

    private fun activeConnected(): ColorOsPodsState? =
        host.active()?.state?.takeIf { it.isConnected }

    private fun unifiedBattery(state: ColorOsPodsState): Int {
        val valid = listOf(state.leftBattery, state.rightBattery).filter { it in 1..100 }
        if (valid.isNotEmpty()) return valid.min()
        return state.caseBattery.takeIf { it in 1..100 } ?: -1
    }

    private fun installEarphoneController() {
        host.before(
            "com.oplus.systemui.qs.slider.detail.data.EarphoneController",
            "getNoiseReductionMode"
        ) { chain, request ->
            request.state.colorOsNoiseMode.takeIf {
                request.state.isConnected &&
                    (chain.args.firstOrNull() as? String).equals(request.state.macAddress, ignoreCase = true)
            }
        }
        host.before(
            "com.oplus.systemui.qs.slider.detail.data.EarphoneController",
            "getSpatialAudioType"
        ) { chain, request ->
            (if (currentCa(request.state)) 1 else 0).takeIf {
                request.state.isConnected &&
                    (chain.args.firstOrNull() as? String).equals(request.state.macAddress, ignoreCase = true)
            }
        }
    }

    private fun installNoiseTile() {
        runCatching {
            val cls = host.loader.loadClass(
                "com.oplus.systemui.qs.slider.detail.tile.volume.NoiseReductionDetailTile"
            )
            val isAvail = cls.getDeclaredMethod("isAvailable")
            host.module.hook(isAvail).intercept { chain ->
                if (activeConnected() != null) true else chain.proceed()
            }

            val update = cls.declaredMethods.firstOrNull {
                it.name == "handleUpdateState" && it.parameterCount == 2 &&
                    it.parameterTypes[0].name.endsWith("BooleanState")
            }
            if (update != null) {
                host.module.hook(update).intercept { chain ->
                    val res = chain.proceed()
                    val podState = activeConnected() ?: return@intercept res
                    trackTile(noiseTiles, chain.thisObject)
                    val tileState = chain.args.firstOrNull() ?: return@intercept res
                    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
                    val mode = currentAnc(podState)
                    val title = if (isDe) "Geräuschkontrolle" else "Noise control"
                    val sub = when (mode) {
                        0 -> "—"
                        1 -> if (isDe) "Aus" else "Off"
                        4 -> if (isDe) "Adaptiv" else "Adaptive"
                        3 -> if (isDe) "Transparenz" else "Transparency"
                        else -> if (isDe) "Geräuschunterdr." else "Noise Canceling"
                    }
                    val iconName = when (mode) {
                        1 -> "qs_detail_tile_noise_reduction_open"
                        2 -> "qs_detail_tile_noise_reduction_open"
                        4 -> "qs_detail_tile_noise_reduction_adaptive"
                        3 -> "qs_detail_tile_noise_reduction_transparent"
                        else -> null
                    }
                    applyTileState(tileState, active = mode != 1, label = title, secondary = sub, iconName = iconName)
                    res
                }
            }

            val click = cls.declaredMethods.firstOrNull { it.name == "handleClick" }
            if (click != null) {
                host.module.hook(click).intercept { chain ->
                    val podState = activeConnected() ?: return@intercept chain.proceed()
                    val mask = podState.cycleMask.takeIf { Integer.bitCount(it and 0x0F) >= 2 } ?: 0x0E
                    val cycleOrder = buildList {
                        if ((mask and 0x02) != 0) add(2) // Noise Cancellation
                        if ((mask and 0x08) != 0) add(4) // Adaptive
                        if ((mask and 0x04) != 0) add(3) // Transparency
                        if ((mask and 0x01) != 0 && podState.allowOffMode) add(1) // Off
                    }.ifEmpty { listOf(2, 4, 3) }
                    val cur = currentAnc(podState)
                    val idx = cycleOrder.indexOf(cur)
                    val nextMode = if (idx >= 0) cycleOrder[(idx + 1) % cycleOrder.size] else cycleOrder.first()
                    optimisticAnc = nextMode
                    optimisticAncAt = System.currentTimeMillis()
                    sendControl(podState.macAddress, "anc", nextMode)
                    refreshSingleTile(chain.thisObject)
                    null
                }
            }
            Log.i(TAG, "SystemUI NoiseReductionDetailTile hooks installed")
        }.onFailure { Log.d(TAG, "NoiseReductionDetailTile unavailable", it) }
    }

    private fun installConversationAwarenessTile() {
        runCatching {
            val cls = host.loader.loadClass(
                "com.oplus.systemui.qs.slider.detail.tile.volume.SpatialAudioDetailTile"
            )
            val isAvail = cls.getDeclaredMethod("isAvailable")
            host.module.hook(isAvail).intercept { chain ->
                if (activeConnected() != null) true else chain.proceed()
            }

            val update = cls.declaredMethods.firstOrNull {
                it.name == "handleUpdateState" && it.parameterCount == 2 &&
                    it.parameterTypes[0].name.endsWith("BooleanState")
            }
            if (update != null) {
                host.module.hook(update).intercept { chain ->
                    val res = chain.proceed()
                    val podState = activeConnected() ?: return@intercept res
                    trackTile(caTiles, chain.thisObject)
                    val tileState = chain.args.firstOrNull() ?: return@intercept res
                    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
                    val on = currentCa(podState)
                    val title = if (isDe) "Konversationserkennung" else "Conversation awareness"
                    val sub = if (on) {
                        if (isDe) "Ein" else "On"
                    } else {
                        if (isDe) "Aus" else "Off"
                    }
                    applyTileState(tileState, active = on, label = title, secondary = sub)
                    res
                }
            }

            val click = cls.declaredMethods.firstOrNull { it.name == "handleClick" }
            if (click != null) {
                host.module.hook(click).intercept { chain ->
                    val podState = activeConnected() ?: return@intercept chain.proceed()
                    val nextOn = !currentCa(podState)
                    optimisticCa = nextOn
                    optimisticCaAt = System.currentTimeMillis()
                    sendControl(podState.macAddress, "ca", if (nextOn) 1 else 0)
                    refreshSingleTile(chain.thisObject)
                    null
                }
            }
            Log.i(TAG, "SystemUI Conversation Awareness tile hooks installed")
        }.onFailure { Log.d(TAG, "SpatialAudioDetailTile unavailable", it) }
    }

    private fun installBatteryLevelHooks() {
        runCatching {
            val cachedCls = host.loader.loadClass("com.android.settingslib.bluetooth.CachedBluetoothDevice")
            val getAddr = cachedCls.getMethod("getAddress")
            val getBat = cachedCls.getMethod("getBatteryLevel")
            host.module.hook(getBat).intercept { chain ->
                val original = (chain.proceed() as? Int) ?: -1
                if (original in 1..100) return@intercept original
                val podState = activeConnected() ?: return@intercept original
                val addr = runCatching { getAddr.invoke(chain.thisObject) as? String }.getOrNull()
                if (addr.equals(podState.macAddress, ignoreCase = true)) {
                    val level = unifiedBattery(podState)
                    if (level in 1..100) return@intercept level
                }
                original
            }
            Log.i(TAG, "SystemUI CachedBluetoothDevice.getBatteryLevel hook installed")
        }.onFailure { Log.d(TAG, "CachedBluetoothDevice.getBatteryLevel unavailable", it) }

        runCatching {
            val getBat = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            host.module.hook(getBat).intercept { chain ->
                val original = (chain.proceed() as? Int) ?: -1
                if (original in 1..100) return@intercept original
                val podState = activeConnected() ?: return@intercept original
                val dev = chain.thisObject as? BluetoothDevice ?: return@intercept original
                if (dev.address.equals(podState.macAddress, ignoreCase = true)) {
                    val level = unifiedBattery(podState)
                    if (level in 1..100) return@intercept level
                }
                original
            }
        }.onFailure { Log.d(TAG, "BluetoothDevice.getBatteryLevel unavailable", it) }
    }

    private fun resolveSystemUiIcon(iconName: String, tileState: Any? = null): Any? {
        return runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context ?: return null
            val resId = app.resources.getIdentifier(iconName, "drawable", "com.android.systemui")
            if (resId == 0) {
                Log.w(TAG, "SystemUI drawable not found: $iconName")
                return null
            }
            val existingIcon = tileState?.let {
                runCatching { getField(it.javaClass, it, "icon") }.getOrNull()
            }
            val candidateClasses = buildList {
                runCatching { host.loader.loadClass("com.android.systemui.qs.tileimpl.QSTileImpl\$ResourceIcon") }.getOrNull()?.let { add(it) }
                existingIcon?.javaClass?.let { add(it) }
            }
            for (cls in candidateClasses) {
                val getMethod = runCatching { cls.getMethod("get", Int::class.javaPrimitiveType) }.getOrNull()
                if (getMethod != null) {
                    return getMethod.invoke(null, resId)
                }
            }
            // Fallback: DrawableIcon wrapping the resolved drawable
            val drawable = app.resources.getDrawable(resId, app.theme) ?: return null
            val drawableIconCls = host.loader.loadClass("com.android.systemui.qs.tileimpl.QSTileImpl\$DrawableIcon")
            drawableIconCls.getConstructor(android.graphics.drawable.Drawable::class.java).newInstance(drawable)
        }.onFailure { Log.w(TAG, "Could not resolve SystemUI icon $iconName", it) }.getOrNull()
    }

    private fun getField(cls: Class<*>, target: Any, name: String): Any? {
        var c: Class<*>? = cls
        while (c != null) {
            val f = runCatching { c.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return f.get(target)
            }
            c = c.superclass
        }
        return null
    }

    private fun applyTileState(
        tileState: Any,
        active: Boolean,
        label: String,
        secondary: String,
        iconName: String? = null
    ) {
        runCatching {
            val cls = tileState.javaClass
            setField(cls, tileState, "state", if (active) 2 else 1)
            setField(cls, tileState, "value", active)
            setField(cls, tileState, "label", label)
            setField(cls, tileState, "secondaryLabel", secondary)
            if (iconName != null) {
                resolveSystemUiIcon(iconName, tileState)?.let { iconObj ->
                    setField(cls, tileState, "icon", iconObj)
                    setField(cls, tileState, "iconSupplier", java.util.function.Supplier<Any> { iconObj })
                }
            }
        }.onFailure { Log.w(TAG, "Could not update QS detail tile state", it) }
    }

    private fun setField(cls: Class<*>, target: Any, name: String, value: Any?) {
        var c: Class<*>? = cls
        while (c != null) {
            val f = runCatching { c.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                f.set(target, value)
                return
            }
            c = c.superclass
        }
    }

    private fun trackTile(list: MutableList<WeakReference<Any>>, tile: Any?) {
        if (tile == null) return
        synchronized(list) {
            list.removeAll { it.get() == null }
            if (list.none { it.get() === tile }) list.add(WeakReference(tile))
        }
    }

    private fun refreshTiles(list: MutableList<WeakReference<Any>>) {
        val snapshot = synchronized(list) {
            list.removeAll { it.get() == null }
            list.mapNotNull { it.get() }
        }
        snapshot.forEach { refreshSingleTile(it) }
    }

    private fun refreshSingleTile(tile: Any?) {
        if (tile == null) return
        runCatching {
            var c: Class<*>? = tile.javaClass
            while (c != null) {
                val m1 = c.declaredMethods.firstOrNull {
                    it.name == "refreshState" && it.parameterCount == 1
                }
                if (m1 != null) {
                    m1.isAccessible = true
                    m1.invoke(tile, null)
                    return
                }
                val m0 = c.declaredMethods.firstOrNull {
                    it.name == "refreshState" && it.parameterCount == 0
                }
                if (m0 != null) {
                    m0.isAccessible = true
                    m0.invoke(tile)
                    return
                }
                c = c.superclass
            }
        }
    }

    private fun sendControl(mac: String, kind: String, value: Int) {
        runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context ?: return
            app.sendColorOsControl(
                Intent(ACTION_COLOROS_CONTROL)
                    .setPackage("me.kavishdevar.librepods")
                    .putExtra("mac", mac)
                    .putExtra("kind", kind)
                    .putExtra("value", value)
            )
            Log.i(TAG, "SystemUI Volume Detail forwarded $kind=$value to LibrePods")
        }.onFailure { Log.w(TAG, "SystemUI control broadcast failed", it) }
    }
}
