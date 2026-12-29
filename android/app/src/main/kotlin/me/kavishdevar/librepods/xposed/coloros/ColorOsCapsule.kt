// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.util.Log
import java.lang.ref.WeakReference

private const val CORE = "com.heytap.mydevices.plugin.airpods.core."
private const val SEEDLING_HELPER = "com.heytap.mydevices.core.seedling.SeedlingCardHelper"
private const val CAPSULE_INFO = "com.oplus.mydevices.domain.entities.linkage.CapsuleInfo"
private const val CAPSULE_TYPE = "com.oplus.mydevices.domain.entities.linkage.CapsuleType"
private const val BATTERY_INFO = "com.oplus.mydevices.domain.entities.device.BatteryInfo"
private const val BATTERY_TYPE = "com.oplus.mydevices.domain.entities.device.BatteryType"

private const val SEEDLING_PROVIDER = "com.heytap.mydevices.core.seedling.DeviceSeedlingCardWidgetProvider"

internal class ColorOsCapsule(private val host: ColorOsHost) {
    private var seedling = WeakReference<Any>(null)
    private var provider = WeakReference<Any>(null)
    private var activeMac: String? = null
    private var lastHandledTriggerTime = 0L
    private val allowNativeCapsuleCall = ThreadLocal.withInitial { false }

    private fun installCompactLabel(seedlingClass: Class<*>) {
        runCatching {
            val info = host.loader.loadClass(CAPSULE_INFO)
            val mac = info.getMethod("getMac")
            val producerGetter = seedlingClass.declaredMethods.firstOrNull {
                it.parameterCount == 0 &&
                    it.returnType.declaredMethods.any { m ->
                        m.name == "q" && m.returnType == String::class.java &&
                            m.parameterTypes.singleOrNull() == info
                    }
            } ?: return
            val method = producerGetter.returnType.getDeclaredMethod("q", info)
            host.module.hook(method).intercept { chain ->
                val label = chain.proceed() as? String ?: return@intercept null
                val percent = label.any { it == '%' || it == '٪' || it == '％' }
                if (!percent || label.any { it.isLetter() }) return@intercept label
                val matches = runCatching {
                    val address = host.module.getInvoker(mac).invoke(chain.args[0]) as? String
                    host.matchesPods(address)
                }.getOrDefault(false)
                if (matches) COMPACT_SPACER else label
            }
        }.onFailure { Log.d(TAG, "Compact AirPods label unavailable", it) }
    }

    fun install() {
        // Keep ColorOS' own icon helpers and model-specific artwork in charge.
        runCatching {
            val seed = host.loader.loadClass(SEEDLING_HELPER)
            installCompactLabel(seed)
            val ctor = seed.declaredConstructors.first { it.parameterCount == 2 }
            host.module.hook(ctor).intercept { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { seedling = WeakReference(it) }
                result
            }
        }.onFailure { Log.d(TAG, "Seedling constructor unavailable") }

        runCatching {
            val prov = host.loader.loadClass(SEEDLING_PROVIDER)
            val ctor = prov.declaredConstructors.first { it.parameterCount == 0 }
            host.module.hook(ctor).intercept { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { provider = WeakReference(it) }
                result
            }
        }.onFailure { Log.d(TAG, "Seedling provider constructor unavailable") }

        // Block unsolicited ColorOS AirpodsManager Connected Live Alert triggers for LibrePods AirPods
        // so the Live Alert ONLY fires on LibrePods' explicit in-ear-on-connect trigger.
        runCatching {
            val mgrCls = host.loader.loadClass(CORE + "AirpodsManager")
            val helperCls = mgrCls.getDeclaredField("capsuleHelper").type
            val showMethod = helperCls.getDeclaredMethod(
                "f", String::class.java, String::class.java, String::class.java,
                IntArray::class.java, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE
            )
            host.module.hook(showMethod).intercept { chain ->
                val mac = chain.args.getOrNull(0) as? String
                if (allowNativeCapsuleCall.get() != true && host.matchesPods(mac)) {
                    Log.d(TAG, "Blocked unsolicited ColorOS AirPods capsule trigger for $mac")
                    return@intercept null
                }
                chain.proceed()
            }
            Log.i(TAG, "Installed unsolicited AirPods capsule guard on ${helperCls.name}.f")
        }.onFailure { Log.d(TAG, "AirPods capsule guard unavailable", it) }
    }

    private fun resolveSeedling(): Any? {
        seedling.get()?.let { return it }
        val prov = provider.get() ?: return null
        return runCatching {
            val getter = prov.javaClass.getDeclaredMethod("getSeedlingCardHelper")
                .apply { isAccessible = true }
            val resolved = host.module.getInvoker(getter).invoke(prov)
            if (resolved != null) seedling = WeakReference(resolved)
            resolved
        }.onFailure { Log.w(TAG, "Could not resolve SeedlingCardHelper via provider", it) }.getOrNull()
    }

    private fun legacyManager(): Any? {
        val type = runCatching { host.loader.loadClass(CORE + "AirpodsManager") }.getOrNull() ?: return null
        val instance = type.getDeclaredField("instance").apply { isAccessible = true }.get(null)
        if (instance != null) return instance
        val seed = seedling.get() ?: return null
        val companion = type.getField("Companion").get(null) ?: return null
        val factory = companion.javaClass.declaredMethods.single {
            it.returnType == type && it.parameterTypes.singleOrNull() == seed.javaClass
        }
        factory.isAccessible = true
        return host.module.getInvoker(factory).invoke(companion, seed)
    }

    private fun hasLegacyAirPodsPlugin(): Boolean =
        runCatching { host.loader.loadClass(CORE + "AirpodsManager") }.isSuccess

    private fun buildCapsuleInfo(state: ColorOsPodsState): Any {
        val infoClass = host.loader.loadClass(CAPSULE_INFO)
        val typeClass = host.loader.loadClass(CAPSULE_TYPE)
        val batteryInfoClass = host.loader.loadClass(BATTERY_INFO)
        val batteryTypeClass = host.loader.loadClass(BATTERY_TYPE)

        fun enumValue(cls: Class<*>, name: String): Any =
            cls.enumConstants!!.first { (it as Enum<*>).name == name }

        val batteryCtor = batteryInfoClass.getDeclaredConstructor(
            batteryTypeClass, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }

        val batteries = buildList {
            if (state.leftBattery in 0..100) {
                add(batteryCtor.newInstance(enumValue(batteryTypeClass, "LEFT"), state.leftBattery, state.leftCharging))
            }
            if (state.rightBattery in 0..100) {
                add(batteryCtor.newInstance(enumValue(batteryTypeClass, "RIGHT"), state.rightBattery, state.rightCharging))
            }
            if (state.caseBattery in 0..100) {
                add(batteryCtor.newInstance(enumValue(batteryTypeClass, "BOX"), state.caseBattery, state.caseCharging))
            }
        }

        val infoCtor = infoClass.declaredConstructors.first { it.parameterCount == 10 }.apply {
            isAccessible = true
        }
        return infoCtor.newInstance(
            state.macAddress,
            "AirPods",
            state.macAddress,
            state.capsuleIconUri,
            state.deviceName,
            "",
            enumValue(typeClass, "CONNECTED"),
            null,
            batteries,
            2
        )
    }

    private var wasInEar = false
    private var lastBatteries: IntArray? = null

    private fun hideViaSeedling(seed: Any) {
        runCatching {
            val hide = seed.javaClass.declaredMethods.firstOrNull {
                it.name == "i" && it.returnType == Void.TYPE && it.parameterCount == 0
            } ?: return
            hide.isAccessible = true
            host.module.getInvoker(hide).invoke(seed)
            Log.i(TAG, "ColorOS Fluid Cloud capsule hidden via SeedlingCardHelper")
        }.onFailure { Log.w(TAG, "Could not hide SeedlingCardHelper capsule", it) }
    }

    private fun showViaSeedling(seed: Any, state: ColorOsPodsState, allowStart: Boolean) {
        val seedClass = seed.javaClass
        val infoClass = host.loader.loadClass(CAPSULE_INFO)
        val capsuleInfo = buildCapsuleInfo(state)

        val cardField = seedClass.declaredFields.firstOrNull {
            it.type.name == "com.oplus.pantanal.seedling.bean.SeedlingCard"
        }?.apply { isAccessible = true }
        val activeCard = cardField?.get(seed)

        if (activeCard != null && activeMac.equals(state.macAddress, ignoreCase = true)) {
            val update = seedClass.declaredMethods.firstOrNull {
                it.returnType == Void.TYPE && it.parameterTypes.singleOrNull() == infoClass
            }
            if (update != null) {
                update.isAccessible = true
                host.module.getInvoker(update).invoke(seed, capsuleInfo)
                Log.i(TAG, "ColorOS Fluid Cloud capsule updated via SeedlingCardHelper")
                return
            }
        }

        if (!allowStart) return

        val start = seedClass.declaredMethods.first {
            it.returnType == Void.TYPE && it.parameterCount == 2 && it.parameterTypes[0] == infoClass
        }.apply { isAccessible = true }
        host.module.getInvoker(start).invoke(seed, capsuleInfo, null)
        activeMac = state.macAddress
        Log.i(TAG, "ColorOS Fluid Cloud capsule started via SeedlingCardHelper")
    }

    fun hide() {
        if (android.app.Application.getProcessName() != MY_DEVICES) return
        activeMac = null
        resolveSeedling()?.let { hideViaSeedling(it) }
    }

    fun show(request: MockRequest, attempt: Int = 0) {
        if (host.active() !== request) return
        val state = request.state
        val isMock = !request.persistent

        if (!isMock) {
            if (!state.isConnected) {
                if (wasInEar || activeMac != null) {
                    wasInEar = false
                    activeMac = null
                    lastBatteries = null
                    if (!hasLegacyAirPodsPlugin() && android.app.Application.getProcessName() == MY_DEVICES) {
                        resolveSeedling()?.let { hideViaSeedling(it) }
                    }
                }
                return
            }
            // The profile can connect before the first in-ear packet arrives.
            val connecting = System.currentTimeMillis() - state.capsuleTriggerTime in 0L..7_500L
            if (!state.inEar && !connecting) {
                if (wasInEar || activeMac != null) {
                    wasInEar = false
                    activeMac = null
                    lastBatteries = null
                    if (!hasLegacyAirPodsPlugin() && android.app.Application.getProcessName() == MY_DEVICES) {
                        resolveSeedling()?.let { hideViaSeedling(it) }
                    }
                }
                return
            }
        } else if (!state.isConnected) {
            return
        }

        // Only fire a NEW Connected Live Alert when LibrePods explicitly triggered it on in-ear connect
        // (or on manual mock), never from polling flickers or MyDevices restarts.
        val triggerAge = System.currentTimeMillis() - state.capsuleTriggerTime
        val freshTrigger = state.capsuleTriggerTime > 0L &&
            state.capsuleTriggerTime != lastHandledTriggerTime &&
            triggerAge in 0L..15_000L
        val enteredEar = isMock || freshTrigger
        val batteries = state.batteries()
        val batteriesChanged = lastBatteries == null || !lastBatteries.contentEquals(batteries)
        if (!enteredEar && (!batteriesChanged || activeMac == null)) return

        runCatching {
            if (android.app.Application.getProcessName() != MY_DEVICES) return
            if (hasLegacyAirPodsPlugin()) {
                // capsuleHelper.f() always opens a new popup, so only call it on explicit trigger or mock.
                if (!enteredEar) return
                val manager = legacyManager()
                if (manager == null) {
                    if (attempt < 10) host.main.postDelayed({ show(request, attempt + 1) }, 1000)
                    else Log.w(TAG, "ColorOS AirpodsManager unavailable in " + android.app.Application.getProcessName())
                    return
                }
                val helper = manager.javaClass.getDeclaredField("capsuleHelper")
                    .apply { isAccessible = true }.get(manager) ?: error("No capsule helper")
                val show = helper.javaClass.getDeclaredMethod(
                    "f", String::class.java, String::class.java, String::class.java,
                    IntArray::class.java, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE
                ).apply { isAccessible = true }
                allowNativeCapsuleCall.set(true)
                try {
                    host.module.getInvoker(show).invoke(
                        helper, state.macAddress, state.deviceName, state.deviceName,
                        batteries, false, false
                    )
                } finally {
                    allowNativeCapsuleCall.set(false)
                }
                if (!isMock) {
                    lastHandledTriggerTime = state.capsuleTriggerTime
                    wasInEar = true
                    activeMac = state.macAddress
                    lastBatteries = batteries
                }
                Log.i(TAG, "ColorOS native capsule started from LibrePods")
            } else {
                val seed = resolveSeedling()
                if (seed == null) {
                    if (attempt < 10) host.main.postDelayed({ show(request, attempt + 1) }, 1000)
                    else Log.w(TAG, "ColorOS SeedlingCardHelper unavailable in " + android.app.Application.getProcessName())
                    return
                }
                showViaSeedling(seed, state, allowStart = enteredEar)
                if (!isMock) {
                    if (freshTrigger) lastHandledTriggerTime = state.capsuleTriggerTime
                    wasInEar = true
                    activeMac = state.macAddress
                    lastBatteries = batteries
                }
            }
        }.onFailure { Log.w(TAG, "ColorOS capsule invocation failed", it) }
    }
}
