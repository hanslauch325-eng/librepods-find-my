package me.kavishdevar.librepods

import android.app.Application
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.room3.Room
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.billing.BillingManager
import me.kavishdevar.librepods.billing.BillingProviderFactory
import me.kavishdevar.librepods.core.utils.GestureFeedback
import me.kavishdevar.librepods.findmy.macadi.MacAdiService
import me.kavishdevar.librepods.database.LibrePodsDatabase
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.presentation.overlays.ProximityCardWindow
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.AppleRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository
import me.kavishdevar.librepods.repository.WidgetConfigRepository
import me.kavishdevar.librepods.workout.WorkoutManager
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService
import me.kavishdevar.librepods.utils.XposedServiceHolder
import me.kavishdevar.librepods.utils.XposedState

class LibrePodsApplication: Application(), XposedServiceHelper.OnServiceListener, DefaultLifecycleObserver {
    lateinit var database: LibrePodsDatabase
        private set

    val appleRepository by lazy { AppleRepository(database.appleDao()) }
    val appDataRepository by lazy { AppDataRepository(database.appSettingsDao(), database.appStateDao()) }
    val widgetConfigRepository by lazy { WidgetConfigRepository(database.widgetConfigDao()) }

    val recordingRepository by lazy { RecordingRepository(applicationContext) }
    val heartRateRepository by lazy { HeartRateRepository(database.heartRateDao()) }

    /**
     * Running heart-rate workout. Singleton so the service (measurement + notification)
     * and UI (workout screen) share the same state.
     */
    val workoutManager by lazy { WorkoutManager() }

    /**
     * "Notify When Left Behind" monitor. Singleton so LibrePodsService,
     * notification actions, NearbyFinder, and the Find My UI share the same state.
     */
    val leftBehindMonitor by lazy {
        me.kavishdevar.librepods.findmy.LeftBehindMonitor(applicationContext)
    }

    /**
     * Periodic + reactive owner keep-alive and BLE case battery manager (Phase 1).
     */
    val ownerKeepAliveManager by lazy {
        me.kavishdevar.librepods.findmy.OwnerKeepAliveManager(applicationContext)
    }

    val healthConnectClient: HealthConnectClient? by lazy {
        val status = HealthConnectClient.getSdkStatus(this)
        if (status == HealthConnectClient.SDK_AVAILABLE) {
            HealthConnectClient.getOrCreate(this)
        } else {
            null
        }
    }

    lateinit var islandWindow: IslandWindow
        private set

    lateinit var proximityCardWindow: ProximityCardWindow
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        // **The emulated Mac runs in its own process (`:macadi`) — and needs none of this.**
        // Database, billing, Xposed integration, and overlay windows add seconds to startup;
        // in a process that only hosts a service, this is not just unnecessary but harmful:
        // the OEM process manager kills such an expensive startup
        // (observed on ColorOS: the process died 478 ms after binding, without an error).
        if (isMacAdiProcess()) {
            super<Application>.onCreate()
            return
        }

        // Scriptable trigger for on-device testing: if files/findmy/autotest is present, the
        // Anisette self-test runs once and logs its report. This removes the need for UI clicks
        // (and coordinates that shift with layout changes) during test iterations.
        //
        // **Do not run directly here.** The test starts CPython and binds the :macadi process;
        // running it inside the `onCreate` startup window causes a "start timeout" (Android
        // kills the process if `bindApplication` takes longer than ~10 s). Therefore, defer it
        // via the main looper until startup has completed.
        Handler(Looper.getMainLooper()).postDelayed({ maybeRunAnisetteSelfTest() }, 5_000L)

        instance = this
        XposedState.refreshRemotePrefs()
        me.kavishdevar.librepods.core.privileged.PrivilegedShell.init()
        me.kavishdevar.librepods.utils.SettingsSavedToast.init(this)
        System.loadLibrary("hiddenapi")

        database = Room.databaseBuilder(
            applicationContext,
            LibrePodsDatabase::class.java,
            "librepods.db"
        ).build()

        XposedServiceHelper.registerListener(this)

        runBlocking(Dispatchers.IO) {
            appDataRepository.awaitInitialized()
        }

        islandWindow = IslandWindow(applicationContext, appDataRepository.settings.value)
        proximityCardWindow = ProximityCardWindow(applicationContext, appDataRepository.settings.value)

        scope.launch {
            LibrePodsAccessibilityService.instance.collect {
                Log.d("LibrePodsApplication", "LibrePodsAccessibilityService instance: $it")
                islandWindow.updateContext(it?: applicationContext)
                proximityCardWindow.updateContext(it?: applicationContext)
            }
        }

        scope.launch {
            appDataRepository.settings.collect {
                islandWindow.updateSettings(it)
                proximityCardWindow.updateSettings(it)
            }
        }

        BillingManager.provider = BillingProviderFactory.create(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)

        GestureFeedback.init(this)

        super<Application>.onCreate()

    }

    private fun maybeRunAnisetteSelfTest() {
        val marker = java.io.File(filesDir, "findmy/autotest")
        if (!marker.isFile) return
        marker.delete()
        Thread {
            runCatching {
                me.kavishdevar.librepods.findmy.macadi.MacAdiAnisetteTest.run(this)
            }.onFailure {
                Log.e("LibrePodsAutotest", "anisette test failed", it)
            }
        }.start()
    }

    /** Returns whether this process is running solely for the emulated Mac. */
    private fun isMacAdiProcess(): Boolean =
        Application.getProcessName()?.endsWith(MacAdiService.PROCESS_SUFFIX) == true

    override fun onResume(owner: LifecycleOwner) {
        BillingManager.provider.queryPurchases()
        XposedState.isAvailable = XposedServiceHolder.service != null
        XposedState.bluetoothScopeEnabled = XposedServiceHolder.service?.scope?.contains("com.google.android.bluetooth") == true || XposedServiceHolder.service?.scope?.contains("com.android.bluetooth") == true
        XposedState.refreshRemotePrefs()
        me.kavishdevar.librepods.core.privileged.PrivilegedShell.refreshStatus(checkRoot = false)
    }

    override fun onServiceBind(service: XposedService) {
        XposedServiceHolder.service = service
        XposedState.isAvailable = true
        XposedState.bluetoothScopeEnabled = XposedServiceHolder.service?.scope?.contains("com.google.android.bluetooth") == true || XposedServiceHolder.service?.scope?.contains("com.android.bluetooth") == true
        XposedState.refreshRemotePrefs()
        me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.onVendorIdHookChanged(
            this,
            XposedState.isVendorIdHookEnabled
        )
    }

    override fun onServiceDied(p0: XposedService) {
        XposedServiceHolder.service = null
        XposedState.isAvailable = false
    }

    companion object {
        @Volatile
        var instance: LibrePodsApplication? = null
            private set
    }
}
