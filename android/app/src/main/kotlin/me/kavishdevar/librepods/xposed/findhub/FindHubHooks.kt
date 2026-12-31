package me.kavishdevar.librepods.xposed.findhub

import android.annotation.SuppressLint
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "FindHubHooks"

/**
 * Xposed hook module for Google Find Hub (`com.google.android.apps.adm`).
 *
 * Injects LibrePods-managed AirPods into Google Find Hub's device list, supplies their
 * Apple Find My location and battery levels, intercepts Play Sound / Stop Sound (routing
 * to LibrePods's BudSoundPlayer & CaseSoundPlayer), and feeds live BLE RSSI/distance into
 * Google Find Hub's native Nearby Finding UI.
 */
@SuppressLint("PrivateApi")
internal object FindHubHooks {
    private val installed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var classLoader: ClassLoader? = null
    @Volatile
    private var remotePrefs: SharedPreferences? = null
    @Volatile
    private var latestState: FindHubAirPodsState? = null
    @Volatile
    private var deviceProtoClass: Class<*>? = null
    @Volatile
    private var cleartextLocationClass: Class<*>? = null
    @Volatile
    private var locationReportClass: Class<*>? = null
    @Volatile
    private var proximityDataClass: Class<*>? = null
    @Volatile
    private var activeProximityVm: Any? = null
    @Volatile
    private var proximityVmUpdateMethod: Method? = null
    @Volatile
    private var guavaOptionalClass: Class<*>? = null
    @Volatile
    private var emptyImmutableMap: Any? = null
    @Volatile
    private var lastInjectedDeviceId: Any? = null
    @Volatile
    private var spotLocalStateInstance: Any? = null
    @Volatile
    private var spotLocalStatePublishMethod: Method? = null
    @Volatile
    private var accessoryStateClass: Class<*>? = null

    fun install(module: XposedModule, packageName: String, loader: ClassLoader) {
        if (packageName != FINDHUB_PACKAGE) return
        if (!installed.compareAndSet(false, true)) return

        classLoader = loader
        remotePrefs = runCatching { module.getRemotePreferences("me.kavishdevar.librepods") }.getOrNull()
        loadStateFromPrefs()

        // Wait for Application.onCreate so we have a valid Context for DEX resolution & receivers.
        val appCls = runCatching { loader.loadClass("com.google.android.apps.adm.app.FmdApplication") }.getOrNull()
            ?: Application::class.java
        val onCreate = runCatching { appCls.getDeclaredMethod("onCreate") }.getOrNull()
            ?: runCatching { Application::class.java.getDeclaredMethod("onCreate") }.getOrNull()
            ?: return

        module.hook(onCreate).intercept { chain ->
            val res = chain.proceed()
            val app = chain.thisObject as? Context
            if (app != null && appContext == null) {
                appContext = app.applicationContext
                setupInProcess(module, app.applicationContext, loader)
            }
            res
        }
        Log.i(TAG, "FindHubHooks bootstrap installed on ${appCls.name}.onCreate()")
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun setupInProcess(module: XposedModule, ctx: Context, loader: ClassLoader) {
        registerStateReceiver(ctx)
        loadStateFromPrefs()

        val classMap = runCatching { FindHubDexResolver.resolve(ctx, loader) }.getOrNull()
        if (classMap == null) {
            Log.w(TAG, "Could not resolve Google Find Hub classes")
            return
        }

        // Resolve unobfuscated Parcelable classes to discover obfuscated proto & local-state types.
        val accStateCls = runCatching {
            loader.loadClass("com.google.android.apps.adm.integrations.accessory.AccessoryLocalDeviceState")
        }.getOrNull()
        if (accStateCls != null) {
            // AccessoryLocalDeviceState constructor has (String, CleartextLocation, Device, ...)
            accStateCls.declaredConstructors.maxByOrNull { it.parameterCount }?.let { ctor ->
                if (ctor.parameterCount >= 10) {
                    cleartextLocationClass = ctor.parameterTypes[1]
                    deviceProtoClass = ctor.parameterTypes[2]
                }
            }
        }
        if (classMap.proximityData.isNotBlank()) {
            proximityDataClass = runCatching { loader.loadClass(classMap.proximityData) }.getOrNull()
        }

        installDeviceListHook(module, loader, classMap)
        installLocateActionHooks(module, loader, classMap)
        installRingRouterAndLocalStateHooks(module, loader, classMap, accStateCls)
        installNearbyHooks(module, loader, classMap)

        // Ask LibrePodsService to push fresh state right away.
        sendCommandToLibrePods(ctx, "refresh_state", FindHubComponent.UNSPECIFIED)
        Log.i(TAG, "FindHubHooks fully active (deviceProto=${deviceProtoClass?.name}, locProto=${cleartextLocationClass?.name})")
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerStateReceiver(ctx: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION_FINDHUB_STATE) return
                val raw = intent.getStringExtra(EXTRA_FINDHUB_STATE_JSON) ?: return
                val decoded = FindHubAirPodsState.decode(raw) ?: return
                latestState = decoded
                pushStateIntoSpotLocalState(decoded)
                if (decoded.nearbyActive) {
                    pushLiveProximityUpdate(decoded)
                }
            }
        }
        val filter = IntentFilter(ACTION_FINDHUB_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, filter)
        }
    }

    private fun loadStateFromPrefs() {
        val prefs = remotePrefs ?: return
        if (!prefs.getBoolean(PREF_FINDHUB_ENABLED, true)) {
            latestState = latestState?.copy(enabled = false)
            return
        }
        FindHubAirPodsState.decode(prefs.getString(PREF_FINDHUB_STATE, null))?.let {
            latestState = it
        }
    }

    private fun currentEnabledState(): FindHubAirPodsState? {
        val st = latestState ?: run {
            loadStateFromPrefs()
            latestState
        }
        if (st == null || !st.enabled || st.canonicId.isBlank()) return null
        return st
    }

    /**
     * Hook 1: DevicesRepositoryImpl.i(List<Device>, Optional, Continuation)
     * Appends our synthetic Spot/Headphones AirPods proto into Google Find Hub's device list.
     */
    private fun installDeviceListHook(module: XposedModule, loader: ClassLoader, map: FindHubClassMap) {
        if (map.devicesRepositoryImpl.isBlank()) return
        val repoCls = runCatching { loader.loadClass(map.devicesRepositoryImpl) }.getOrNull() ?: return
        val updateMethod = repoCls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 3 && m.parameterTypes[0] == List::class.java
        } ?: return

        module.hook(updateMethod).intercept { chain ->
            val st = currentEnabledState()
            val origList = chain.args.getOrNull(0) as? List<*>
            if (st != null && origList != null) {
                val protoCls = deviceProtoClass ?: origList.firstOrNull()?.javaClass
                if (protoCls != null) {
                    deviceProtoClass = protoCls
                    val synthetic = runCatching {
                        FindHubProtoBuilder.parseProto(protoCls, FindHubProtoBuilder.encodeSpotDevice(st))
                    }.onFailure { Log.w(TAG, "Failed to build synthetic Device proto", it) }.getOrNull()

                    if (synthetic != null) {
                        val merged = ArrayList<Any?>(origList.size + 1)
                        for (item in origList) {
                            if (item != null && !isOurDeviceObject(item)) {
                                merged.add(item)
                            }
                        }
                        merged.add(synthetic)
                        val newArgs = chain.args.toTypedArray()
                        newArgs[0] = merged
                        Log.i(TAG, "Injected ${st.deviceName} (${st.canonicId}) into Find Hub device list (total=${merged.size})")
                        return@intercept chain.proceed(newArgs)
                    }
                }
            }
            chain.proceed()
        }
        Log.i(TAG, "Hooked DevicesRepositoryImpl.${updateMethod.name} in ${repoCls.name}")
    }

    /**
     * Hook 1b: LocateActionHandler (Lhgo)
     * - canExecuteLocate(Device) -> true for our AirPods
     * - initiateLocateAction(DeviceIdentifier, int) -> inject our Apple Find My / local
     *   LocationReport directly via LocateActionHandler.l(LocationReport, DeviceIdentifier, Optional, Optional)
     *   instead of hitting Google's servers (which would fail with "Location unavailable").
     * - handleActionError(DeviceIdentifier, boolean) -> suppress server errors for our AirPods.
     */
    private fun installLocateActionHooks(module: XposedModule, loader: ClassLoader, map: FindHubClassMap) {
        if (map.locateActionHandler.isBlank()) return
        val cls = runCatching { loader.loadClass(map.locateActionHandler) }.getOrNull() ?: return

        // Discover LocationReport (Ludp) and Guava Optional (Lruh) from l(Ludp, Lvqs, Optional, Optional)
        cls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 4 && m.returnType == Void.TYPE &&
                m.parameterTypes[2] == m.parameterTypes[3]
        }?.let { m ->
            locationReportClass = m.parameterTypes[0]
            if (guavaOptionalClass == null) {
                guavaOptionalClass = m.parameterTypes[2]
            }
        }

        // Hook canExecuteLocate(Device) -> Boolean
        cls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 1 && m.returnType == java.lang.Boolean.TYPE &&
                (deviceProtoClass == null || m.parameterTypes[0] == deviceProtoClass)
        }?.let { canExec ->
            module.hook(canExec).intercept { chain ->
                val dev = chain.args.getOrNull(0)
                if (dev != null && isOurDeviceObject(dev) && currentEnabledState() != null) {
                    return@intercept true
                }
                chain.proceed()
            }
            Log.i(TAG, "Hooked LocateActionHandler.${canExec.name}(Device) -> canExecuteLocate")
        }

        // Hook initiateLocateAction(DeviceIdentifier, int) -> Void
        cls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 2 && m.parameterTypes[1] == Integer.TYPE && m.returnType == Void.TYPE
        }?.let { initLocate ->
            module.hook(initLocate).intercept { chain ->
                val devId = chain.args.getOrNull(0)
                val st = currentEnabledState()
                if (st != null && devId != null && isOurDeviceObject(devId)) {
                    lastInjectedDeviceId = devId
                    Log.i(TAG, "Intercepted LocateActionHandler.${initLocate.name} for AirPods (hasLoc=${st.hasValidLocation})")
                    pushStateIntoSpotLocalState(st, devId)
                    appContext?.let { sendCommandToLibrePods(it, "warm_up_and_refresh", FindHubComponent.UNSPECIFIED) }
                    return@intercept null
                }
                chain.proceed()
            }
            Log.i(TAG, "Hooked LocateActionHandler.${initLocate.name}(DeviceId, int) -> initiateLocateAction")
        }

        // Hook handleActionError(DeviceIdentifier, boolean) -> Boolean (suppress error UI for our AirPods)
        cls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 2 && m.parameterTypes[1] == java.lang.Boolean.TYPE && m.returnType == java.lang.Boolean.TYPE
        }?.let { handleErr ->
            module.hook(handleErr).intercept { chain ->
                val devId = chain.args.getOrNull(0)
                if (devId != null && isOurDeviceObject(devId) && currentEnabledState() != null) {
                    return@intercept false
                }
                chain.proceed()
            }
        }
    }

    private fun guavaAbsent(optCls: Class<*>): Any? {
        // 1. Try 0-arg static absent() if unobfuscated
        optCls.declaredMethods.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == optCls
        }?.let { m ->
            runCatching { m.isAccessible = true; m.invoke(null) }.getOrNull()?.let { return it }
        }
        // 2. R8 inlines Optional.absent(), leaving Optional.fromNullable(Object) -> invoke with null!
        for (m in optCls.declaredMethods) {
            if (Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                m.parameterTypes[0] == Any::class.java && m.returnType == optCls
            ) {
                val res = runCatching { m.isAccessible = true; m.invoke(null, null) }.getOrNull()
                if (res != null) return res
            }
        }
        return null
    }

    private fun guavaOf(optCls: Class<*>, value: Any): Any? {
        for (m in optCls.declaredMethods) {
            if (Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                m.parameterTypes[0] == Any::class.java && m.returnType == optCls
            ) {
                val res = runCatching { m.isAccessible = true; m.invoke(null, value) }.getOrNull()
                if (res != null) return res
            }
        }
        return null
    }

    private fun pushStateIntoSpotLocalState(
        st: FindHubAirPodsState,
        devId: Any? = lastInjectedDeviceId
    ) {
        val store = spotLocalStateInstance ?: return
        val publish = spotLocalStatePublishMethod ?: return
        val accCls = accessoryStateClass ?: return
        val id = devId ?: return
        val patched = buildAccessoryLocalState(accCls, null, st) ?: return
        mainHandler.post {
            runCatching {
                // SpotLocalState.q(DeviceIdentifier, LocalSpotEnabledDeviceState, 1)
                // Stores the state in Ljjj and notifies both Lgmn UI listener dispatchers.
                publish.invoke(store, id, patched, 1)
                Log.i(TAG, "Published AirPods SpotLocalState (hasLoc=${st.hasValidLocation}, ring=${st.ringingState})")
            }.onFailure { Log.w(TAG, "SpotLocalState publish failed", it) }
        }
    }

    /**
     * Hook 2 & 3:
     * - SpotRingRequestRouterImpl.makeDeviceRing(DeviceIdentifier, ComponentSet, boolean, Volume)
     * - SpotLocalState (Lhjf) for CleartextLocation, Battery & RingingState
     */
    private fun installRingRouterAndLocalStateHooks(
        module: XposedModule,
        loader: ClassLoader,
        map: FindHubClassMap,
        accStateCls: Class<*>?
    ) {
        if (map.spotRingRequestRouterImpl.isBlank()) return
        val routerCls = runCatching { loader.loadClass(map.spotRingRequestRouterImpl) }.getOrNull() ?: return

        // Hook makeDeviceRing(DeviceIdentifier, ComponentSet, boolean ringOrStop, Volume)
        val ringMethod = routerCls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 4 && m.parameterTypes[2] == java.lang.Boolean.TYPE && m.returnType == Void.TYPE
        }
        if (ringMethod != null) {
            module.hook(ringMethod).intercept { chain ->
                val devId = chain.args.getOrNull(0)
                if (devId != null && isOurDeviceObject(devId)) {
                    val compEnum = chain.args.getOrNull(1)
                    val shouldRing = chain.args.getOrNull(2) as? Boolean ?: true
                    val compCode = mapSpotComponentEnum(compEnum)
                    Log.i(TAG, "Intercepted Find Hub Play Sound: shouldRing=$shouldRing component=$compCode")
                    lastInjectedDeviceId = devId

                    val nextState = latestState?.copy(
                        ringingState = if (shouldRing) FindHubRingState.STARTING else FindHubRingState.STOPPING,
                        ringingComponent = compCode
                    )
                    latestState = nextState
                    if (nextState != null) {
                        pushStateIntoSpotLocalState(nextState, devId)
                    }
                    appContext?.let { ctx ->
                        sendCommandToLibrePods(
                            ctx,
                            if (shouldRing) "ring_start" else "ring_stop",
                            compCode
                        )
                    }
                    return@intercept null
                }
                chain.proceed()
            }
            Log.i(TAG, "Hooked SpotRingRequestRouterImpl.${ringMethod.name} in ${routerCls.name}")
        }

        // Discover SpotLocalState (Lhjf) from SpotRingRequestRouterImpl's fields (the field whose class returns AccessoryLocalDeviceState).
        val localStateCls = if (accStateCls != null) {
            routerCls.declaredFields.map { it.type }.firstOrNull { fType ->
                fType.declaredMethods.any { it.returnType == accStateCls && it.parameterCount == 1 }
            }
        } else null

        if (localStateCls != null && accStateCls != null) {
            installLocalStateHooks(module, localStateCls, accStateCls)
        }
    }

    private fun installLocalStateHooks(
        module: XposedModule,
        localStateCls: Class<*>,
        accStateCls: Class<*>
    ) {
        accessoryStateClass = accStateCls

        val accStateMethods = localStateCls.declaredMethods.filter { m ->
            m.parameterCount == 1 && m.returnType == accStateCls
        }
        val spotStateCls = runCatching {
            accStateCls.classLoader?.loadClass("com.google.android.apps.adm.integrations.spot.LocalDeviceSpotState")
        }.getOrNull()
        val spotEnabledIface = runCatching {
            accStateCls.classLoader?.loadClass("com.google.android.apps.adm.integrations.spot.LocalSpotEnabledDeviceState")
        }.getOrNull()
        // SpotLocalState.q(DeviceIdentifier, LocalSpotEnabledDeviceState, int) -> Void
        // (IMPORTANT: distinct from AccessoryStateManager.w(DeviceId, AccessoryLocalDeviceState) merged into Lhjf!)
        if (spotEnabledIface != null) {
            spotLocalStatePublishMethod = localStateCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 3 &&
                    m.parameterTypes[1] == spotEnabledIface &&
                    m.parameterTypes[2] == Integer.TYPE &&
                    m.returnType == Void.TYPE
            }?.apply { isAccessible = true }
        }
        val ringStateCls = runCatching {
            accStateCls.classLoader?.loadClass("com.google.android.apps.adm.integrations.spot.SpotDeviceRingingState")
        }.getOrNull()
        val getRingStateMethod = if (ringStateCls != null) {
            localStateCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 1 && m.returnType == ringStateCls
            }
        } else null
        val getSpotStateMethod = if (spotStateCls != null) {
            localStateCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 1 && m.returnType == spotStateCls
            }
        } else null
        val getSpotEnabledMethod = if (spotEnabledIface != null) {
            localStateCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 1 && m.returnType == spotEnabledIface
            }
        } else null

        for (m in accStateMethods) {
            module.hook(m).intercept { chain ->
                val arg0 = chain.args.getOrNull(0)
                val st = currentEnabledState()
                if (st != null && arg0 != null && isOurDeviceObject(arg0)) {
                    // NOTE: Do NOT capture spotLocalStateInstance here; O()/s() belong to the
                    // R8-merged AccessoryStateManager instance, not SpotLocalState!
                    val base = runCatching { chain.proceed() }.getOrNull()
                    val patched = buildAccessoryLocalState(accStateCls, base, st)
                    if (patched != null) return@intercept patched
                }
                chain.proceed()
            }
            Log.i(TAG, "Hooked SpotLocalState.${m.name}(${m.parameterTypes[0].simpleName}) -> AccessoryLocalDeviceState")
        }

        if (getSpotEnabledMethod != null) {
            module.hook(getSpotEnabledMethod).intercept { chain ->
                val arg0 = chain.args.getOrNull(0)
                val st = currentEnabledState()
                if (st != null && arg0 != null && isOurDeviceObject(arg0)) {
                    spotLocalStateInstance = chain.thisObject
                    val base = runCatching { chain.proceed() }.getOrNull()
                    val accBase = if (base != null && accStateCls.isInstance(base)) base else null
                    val patched = buildAccessoryLocalState(accStateCls, accBase, st)
                    if (patched != null) return@intercept patched
                }
                chain.proceed()
            }
            Log.i(TAG, "Hooked SpotLocalState.${getSpotEnabledMethod.name} -> LocalSpotEnabledDeviceState")
        }

        if (getSpotStateMethod != null && spotStateCls != null) {
            module.hook(getSpotStateMethod).intercept { chain ->
                val arg0 = chain.args.getOrNull(0)
                val st = currentEnabledState()
                if (st != null && arg0 != null && isOurDeviceObject(arg0)) {
                    spotLocalStateInstance = chain.thisObject
                    lastInjectedDeviceId = arg0
                    val base = runCatching { chain.proceed() }.getOrNull()
                    val built = buildLocalDeviceSpotState(spotStateCls, base, st)
                    if (built != null) return@intercept built
                }
                chain.proceed()
            }
            Log.i(TAG, "Hooked SpotLocalState.${getSpotStateMethod.name} -> LocalDeviceSpotState")
        }

        if (getRingStateMethod != null && ringStateCls != null) {
            module.hook(getRingStateMethod).intercept { chain ->
                val devId = chain.args.getOrNull(0)
                val st = currentEnabledState()
                if (st != null && devId != null && isOurDeviceObject(devId)) {
                    spotLocalStateInstance = chain.thisObject
                    lastInjectedDeviceId = devId
                    val built = buildSpotRingingState(ringStateCls, st)
                    if (built != null) return@intercept built
                }
                chain.proceed()
            }
            Log.i(TAG, "Hooked SpotLocalState.${getRingStateMethod.name} -> SpotDeviceRingingState")
        }
    }

    /**
     * Hook 4: SpotDeviceNearbyFragment + ProximityUiViewModel
     * Starts/stops LibrePods's NearbyFinder when the user opens Find Hub's "Find Nearby" screen
     * for our AirPods, and pushes live BLE RSSI/distance into ProximityUiViewModel.
     */
    private fun installNearbyHooks(module: XposedModule, loader: ClassLoader, map: FindHubClassMap) {
        if (map.spotDeviceNearbyFragment.isBlank() || map.proximityUiViewModel.isBlank()) return
        val fragCls = runCatching { loader.loadClass(map.spotDeviceNearbyFragment) }.getOrNull() ?: return
        val vmCls = runCatching { loader.loadClass(map.proximityUiViewModel) }.getOrNull() ?: return

        // Find the 2-arg ProximityData update method on ProximityUiViewModel: h(ProximityData, ImmutableMap)
        val proxDataCls = proximityDataClass
        if (proxDataCls != null) {
            proximityVmUpdateMethod = vmCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 2 && m.parameterTypes[0] == proxDataCls && m.returnType == Void.TYPE
            }?.apply { isAccessible = true }
            // Discover Guava Optional and ImmutableMap classes from ProximityData & updateMethod
            guavaOptionalClass = proxDataCls.declaredFields.firstOrNull { f ->
                !Modifier.isStatic(f.modifiers) && f.type != java.lang.Boolean.TYPE && f.type != Integer.TYPE
            }?.type
            val mapParamCls = proximityVmUpdateMethod?.parameterTypes?.getOrNull(1)
            if (mapParamCls != null) {
                emptyImmutableMap = mapParamCls.declaredMethods.firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && mapParamCls.isAssignableFrom(m.returnType)
                }?.invoke(null)
            }
        }

        // Find VM field on SpotDeviceNearbyFragment
        val vmField = fragCls.declaredFields.firstOrNull { it.type == vmCls }?.apply { isAccessible = true }

        // Hook Fragment.onResume / onPause (in androidx.fragment, R8 renames or keeps them;
        // SpotDeviceNearbyFragment overrides ak() [onResume] and ai() [onPause]).
        val lifecycleCandidates = fragCls.declaredMethods.filter { m ->
            m.parameterCount == 0 && m.returnType == Void.TYPE && !Modifier.isStatic(m.modifiers)
        }
        for (m in lifecycleCandidates) {
            // Identify onResume by its ProximityUiViewModel restart or hook all 0-arg Fragment overrides safely:
            // Only act when fragment holds our AirPods DeviceIdentifier!
            if (m.name in setOf("ak", "onResume")) {
                module.hook(m).intercept { chain ->
                    val res = chain.proceed()
                    val frag = chain.thisObject
                    if (frag != null && fragmentTargetsOurAirPods(frag)) {
                        activeProximityVm = vmField?.get(frag)
                        appContext?.let { sendCommandToLibrePods(it, "nearby_start", FindHubComponent.UNSPECIFIED) }
                        Log.i(TAG, "Find Hub Nearby screen resumed for AirPods -> started NearbyFinder")
                    }
                    res
                }
            } else if (m.name in setOf("ai", "onPause", "onStop")) {
                module.hook(m).intercept { chain ->
                    val frag = chain.thisObject
                    if (frag != null && fragmentTargetsOurAirPods(frag)) {
                        activeProximityVm = null
                        appContext?.let { sendCommandToLibrePods(it, "nearby_stop", FindHubComponent.UNSPECIFIED) }
                        Log.i(TAG, "Find Hub Nearby screen paused for AirPods -> stopped NearbyFinder")
                    }
                    chain.proceed()
                }
            }
        }
        Log.i(TAG, "Hooked SpotDeviceNearbyFragment (${fragCls.name}) & ProximityUiViewModel (${vmCls.name})")
    }

    private fun pushLiveProximityUpdate(state: FindHubAirPodsState) {
        val vm = activeProximityVm ?: return
        val updateMethod = proximityVmUpdateMethod ?: return
        val proxCls = proximityDataClass ?: return
        val optCls = guavaOptionalClass ?: return
        val emptyMap = emptyImmutableMap ?: return

        val proxObj = buildProximityData(proxCls, optCls, state) ?: return
        mainHandler.post {
            runCatching {
                updateMethod.invoke(vm, proxObj, emptyMap)
            }.onFailure { Log.w(TAG, "Failed to push ProximityData into ProximityUiViewModel", it) }
        }
    }

    private fun buildProximityData(
        proxCls: Class<*>,
        optCls: Class<*>,
        state: FindHubAirPodsState
    ): Any? = runCatching {
        val absent = guavaAbsent(optCls) ?: return null
        val sigOpt = if (state.nearbySignalStrength > 0.0) {
            guavaOf(optCls, state.nearbySignalStrength.coerceIn(0.0, 1.0)) ?: absent
        } else absent
        val distOpt = if (state.nearbyDistanceMeters > 0.0) {
            guavaOf(optCls, state.nearbyDistanceMeters) ?: absent
        } else absent

        // ProximityData(Optional signalStrength, int precisionFindingStatus, boolean stale,
        //               Optional rangeMeters, Optional debugInfo, Optional estimateSource,
        //               Optional bearingDegs, Optional elevationDegs, boolean isConnected)
        val ctor = proxCls.declaredConstructors.firstOrNull { it.parameterCount == 9 }
            ?.apply { isAccessible = true } ?: return null
        ctor.newInstance(
            sigOpt,
            1, // precisionFindingStatus = NOT_AVAILABLE (uses BLE proximity circle)
            false,
            distOpt,
            absent,
            absent,
            absent,
            absent,
            state.isConnected || state.nearbySignalStrength > 0.0
        )
    }.onFailure { Log.w(TAG, "buildProximityData failed", it) }.getOrNull()

    private fun buildAccessoryLocalState(
        accStateCls: Class<*>,
        base: Any?,
        st: FindHubAirPodsState
    ): Any? = runCatching {
        val locCls = cleartextLocationClass
        val cleartextLoc = if (st.hasValidLocation && locCls != null) {
            FindHubProtoBuilder.parseProto(
                locCls,
                FindHubProtoBuilder.encodeCleartextLocation(st.latitude, st.longitude, st.accuracyMeters)
            )
        } else null

        val ringStateCls = accStateCls.classLoader
            ?.loadClass("com.google.android.apps.adm.integrations.spot.SpotDeviceRingingState")
        val ringState = if (ringStateCls != null) buildSpotRingingState(ringStateCls, st) else null

        val ctor = accStateCls.declaredConstructors.firstOrNull { it.parameterCount == 10 }
            ?.apply { isAccessible = true } ?: return base

        val defaultBase = runCatching {
            accStateCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }.getOrNull()

        val defaultFields = if (defaultBase != null) {
            accStateCls.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .associate { it.name to it.apply { isAccessible = true }.get(defaultBase) }
        } else emptyMap()

        val baseFields = if (base != null) {
            accStateCls.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .associate { it.name to it.apply { isAccessible = true }.get(base) }
        } else emptyMap()

        val spotStateCls = accStateCls.classLoader
            ?.loadClass("com.google.android.apps.adm.integrations.spot.LocalDeviceSpotState")
        val existingSpotState = baseFields["i"] ?: defaultFields["i"]
        val spotState = if (spotStateCls != null) {
            buildLocalDeviceSpotState(spotStateCls, existingSpotState, st) ?: existingSpotState
        } else existingSpotState

        ctor.newInstance(
            baseFields["a"] ?: defaultFields["a"], // currentLocateRequestId
            cleartextLoc ?: baseFields["b"] ?: defaultFields["b"], // cleartextLocation (Lvqi)
            baseFields["c"] ?: defaultFields["c"], // pairedAndroidDevice
            st.isConnected, // isConnectedToThisAndroid
            st.isConnected, // isCurrentlyConnectedViaBluetooth
            st.locationTimestampMs.takeIf { it > 0L } ?: baseFields["f"] ?: defaultFields["f"], // lastSuccessfulLocationFetchedTimeMillis
            baseFields["g"] ?: defaultFields["g"], // ByteString (non-null)
            false,
            spotState, // LocalDeviceSpotState (with LocationReport & isConnectable!)
            ringState ?: baseFields["j"] ?: defaultFields["j"] // SpotDeviceRingingState (non-null)
        )
    }.onFailure { Log.w(TAG, "buildAccessoryLocalState failed", it) }.getOrNull()

    /**
     * Builds a `LocalDeviceSpotState` carrying a `LocalDeviceComponentState` for
     * `DEVICE_COMPONENT_UNSPECIFIED` with our AirPods `LocationReport` (`Ludp`) and
     * `isConnectable = true` so Find Hub renders the map pin, address, timestamp, and
     * the "Find nearby" button.
     */
    private fun buildLocalDeviceSpotState(
        spotStateCls: Class<*>,
        base: Any?,
        st: FindHubAirPodsState
    ): Any? = runCatching {
        val loader = spotStateCls.classLoader ?: return null
        val compStateCls = loader.loadClass("com.google.android.apps.adm.integrations.spot.LocalDeviceComponentState")
        val defaultComp = compStateCls.declaredFields.firstOrNull { f ->
            Modifier.isStatic(f.modifiers) && f.type == compStateCls
        }?.apply { isAccessible = true }?.get(null) ?: return base

        // LocalDeviceComponentState.a() -> Builder (Lhgb)
        val toCompBuilder = compStateCls.declaredMethods.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType != compStateCls &&
                m.returnType.declaredMethods.any { it.parameterCount == 0 && it.returnType == compStateCls }
        }?.apply { isAccessible = true } ?: return base
        val compBuilder = toCompBuilder.invoke(defaultComp) ?: return base
        val compBuilderCls = compBuilder.javaClass

        // Find LocationReport (Ludp) setter on LocalDeviceComponentState.Builder
        val locReportCls = locationReportClass
            ?: compBuilderCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 1 && m.returnType == Void.TYPE &&
                    !m.parameterTypes[0].isPrimitive &&
                    m.parameterTypes[0] != java.lang.Long::class.java &&
                    m.parameterTypes[0] != java.lang.Integer::class.java &&
                    m.parameterTypes[0] != String::class.java
            }?.parameterTypes?.get(0)

        if (st.hasValidLocation && locReportCls != null) {
            locationReportClass = locReportCls
            val reportObj = FindHubProtoBuilder.parseProto(
                locReportCls,
                FindHubProtoBuilder.encodeLocationReport(
                    st.latitude,
                    st.longitude,
                    st.accuracyMeters,
                    st.locationTimestampMs
                )
            )
            if (reportObj != null) {
                compBuilderCls.declaredMethods.firstOrNull { m ->
                    m.parameterCount == 1 && m.parameterTypes[0] == locReportCls
                }?.apply { isAccessible = true }?.invoke(compBuilder, reportObj)
            }
        }

        // Set isConnectable = true (Lhgb.d(boolean) — the boolean setter other than arCoreLightRequested;
        // set both false/true cleanly: in Lhgb, b(Z)=arCoreLightRequested, d(Z)=isConnectable)
        compBuilderCls.declaredMethods.firstOrNull { m ->
            m.name == "d" && m.parameterCount == 1 && m.parameterTypes[0] == java.lang.Boolean.TYPE
        }?.apply { isAccessible = true }?.invoke(compBuilder, true)

        val buildComp = compBuilderCls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 0 && m.returnType == compStateCls
        }?.apply { isAccessible = true } ?: return base
        val compState = buildComp.invoke(compBuilder) ?: return base

        // LocalDeviceSpotState builder (Lhgd): either base.k() or LocalDeviceSpotState.j()
        val spotBuilder = if (base != null) {
            spotStateCls.declaredMethods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 0 &&
                    m.returnType.declaredMethods.any { it.parameterCount == 0 && it.returnType == spotStateCls }
            }?.apply { isAccessible = true }?.invoke(base)
        } else {
            spotStateCls.declaredMethods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 0 &&
                    m.returnType.declaredMethods.any { it.parameterCount == 0 && it.returnType == spotStateCls }
            }?.apply { isAccessible = true }?.invoke(null)
        } ?: return base
        val spotBuilderCls = spotBuilder.javaClass

        // Find putComponent(Lucm, LocalDeviceComponentState)
        val putComp = spotBuilderCls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 2 && m.parameterTypes[1] == compStateCls && m.parameterTypes[0].isEnum
        }?.apply { isAccessible = true } ?: return base
        val compEnumCls = putComp.parameterTypes[0]
        val unspecified = compEnumCls.enumConstants?.firstOrNull {
            (it as Enum<*>).name.contains("UNSPECIFIED")
        } ?: compEnumCls.enumConstants?.firstOrNull() ?: return base
        putComp.invoke(spotBuilder, unspecified, compState)

        // Ensure locationFailure = false and isRetryingLocateRequest = false
        for (m in spotBuilderCls.declaredMethods) {
            if (m.parameterCount == 1 && m.parameterTypes[0] == java.lang.Boolean.TYPE && m.returnType == Void.TYPE) {
                runCatching { m.isAccessible = true; m.invoke(spotBuilder, false) }
            }
        }

        val buildSpot = spotBuilderCls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 0 && m.returnType == spotStateCls
        }?.apply { isAccessible = true } ?: return base
        buildSpot.invoke(spotBuilder)
    }.onFailure { Log.w(TAG, "buildLocalDeviceSpotState failed", it) }.getOrNull()

    private fun buildSpotRingingState(ringStateCls: Class<*>, st: FindHubAirPodsState): Any? = runCatching {
        // SpotDeviceRingingState.l() -> Builder (Lhht)
        val builderFactory = ringStateCls.declaredMethods.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType != ringStateCls && m.returnType != Void.TYPE
        }?.apply { isAccessible = true } ?: return null
        val builder = builderFactory.invoke(null) ?: return null
        val builderCls = builder.javaClass

        // Find LocalRingingState enum (STARTING, RINGING, STOPPING, STOPPED)
        val setRingState = builderCls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 1 && m.parameterTypes[0].isEnum &&
                m.parameterTypes[0].enumConstants?.any { (it as Enum<*>).name == "RINGING" } == true
        }?.apply { isAccessible = true } ?: return null
        val enumCls = setRingState.parameterTypes[0]
        val targetEnumName = when (st.ringingState) {
            FindHubRingState.STARTING -> "STARTING"
            FindHubRingState.RINGING -> "RINGING"
            FindHubRingState.STOPPING -> "STOPPING"
            else -> "STOPPED"
        }
        val enumVal = enumCls.enumConstants?.firstOrNull { (it as Enum<*>).name == targetEnumName } ?: return null
        setRingState.invoke(builder, enumVal)

        // Note: For local Bluetooth ringing (Lqgy), remote ringingRequestId (hht.e) MUST remain
        // absent because hht.a() enforces requestId.isPresent() == remoteRingingAction.isPresent().
        // When actively RINGING, supply BOTH ringingStartTimeMillis (Long) and ringingDurationMillis (Int)
        // so Find Hub displays the live countdown timer and the "Stop sound" button.
        if (st.ringingState == FindHubRingState.RINGING) {
            val setStart = builderCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 1 && m.parameterTypes[0] == java.lang.Long::class.java
            }?.apply { isAccessible = true }
            val setDur = builderCls.declaredMethods.firstOrNull { m ->
                m.parameterCount == 1 && m.parameterTypes[0] == java.lang.Integer::class.java
            }?.apply { isAccessible = true }
            if (setStart != null && setDur != null) {
                setStart.invoke(builder, java.lang.Long.valueOf(System.currentTimeMillis()))
                setDur.invoke(builder, java.lang.Integer.valueOf(60_000))
            }
        }

        val buildMethod = builderCls.declaredMethods.firstOrNull { m ->
            m.parameterCount == 0 && m.returnType == ringStateCls
        }?.apply { isAccessible = true } ?: return null
        buildMethod.invoke(builder)
    }.onFailure { Log.w(TAG, "buildSpotRingingState failed", it) }.getOrNull()

    private fun mapSpotComponentEnum(compEnum: Any?): Int {
        val name = (compEnum as? Enum<*>)?.name ?: return FindHubComponent.UNSPECIFIED
        return when {
            name.contains("LEFT") -> FindHubComponent.LEFT
            name.contains("RIGHT") -> FindHubComponent.RIGHT
            name.contains("CASE") -> FindHubComponent.CASE
            else -> FindHubComponent.UNSPECIFIED
        }
    }

    private fun fragmentTargetsOurAirPods(frag: Any): Boolean {
        return runCatching {
            frag.javaClass.declaredFields.any { f ->
                f.isAccessible = true
                val v = f.get(frag)
                v != null && isOurDeviceObject(v)
            }
        }.getOrDefault(false)
    }

    private fun isOurDeviceObject(obj: Any): Boolean = containsCanonicPrefix(obj, 0)

    /**
     * R8-proof check: obfuscated `GeneratedMessageLite.toString()` strips all `get*()` getters,
     * so `toString()` never contains the `canonicId` string. Instead, walk object fields up to
     * depth 4 (`Device -> DeviceIdentifier -> SpotDeviceIdentifier -> CanonicDeviceId -> String`)
     * to find `librepods-airpods-`.
     */
    private fun containsCanonicPrefix(obj: Any?, depth: Int): Boolean {
        if (obj == null || depth > 4) return false
        if (obj is String) return obj.startsWith(FINDHUB_CANONIC_PREFIX) || obj.contains(FINDHUB_CANONIC_PREFIX)
        val cls = obj.javaClass
        if (cls.isPrimitive || cls.isEnum || obj is Number || obj is Boolean || obj is Char) return false
        val name = cls.name
        if (name.startsWith("java.") || name.startsWith("android.")) return false
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val fType = f.type
                if (fType.isPrimitive || fType.isEnum) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(obj)
                }.getOrNull() ?: continue
                if (v is String) {
                    if (v.contains(FINDHUB_CANONIC_PREFIX)) return true
                } else if (depth < 4 && containsCanonicPrefix(v, depth + 1)) {
                    return true
                }
            }
            c = c.superclass
        }
        return false
    }

    private fun sendCommandToLibrePods(ctx: Context, kind: String, component: Int) {
        runCatching {
            val intent = Intent(ACTION_FINDHUB_COMMAND)
                .setPackage("me.kavishdevar.librepods")
                .putExtra(EXTRA_FINDHUB_CMD_KIND, kind)
                .putExtra(EXTRA_FINDHUB_CMD_COMPONENT, component)
                .putExtra(EXTRA_FINDHUB_CMD_MAC, latestState?.macAddress ?: "")
            ctx.sendBroadcast(intent)
        }.onFailure { Log.w(TAG, "Failed to send Find Hub command $kind", it) }
    }
}
