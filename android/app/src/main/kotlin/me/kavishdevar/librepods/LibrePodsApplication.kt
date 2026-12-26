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
     * Laufendes Herzfrequenz-Workout. Singleton, damit Service (Messung + Notification)
     * und UI (Workout-Screen) denselben Zustand sehen.
     */
    val workoutManager by lazy { WorkoutManager() }

    /**
     * „Notify When Left Behind“-Monitor. Singleton, damit LibrePodsService,
     * Notification-Aktionen, NearbyFinder und Find-My-UI denselben Zustand teilen.
     */
    val leftBehindMonitor by lazy {
        me.kavishdevar.librepods.findmy.LeftBehindMonitor(applicationContext)
    }

    /**
     * Periodischer + reaktiver Owner-Keep-Alive & BLE-Case-Akku-Manager (Phase 1).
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
        // **Der emulierte Mac laeuft in einem eigenen Prozess (`:macadi`) - und dort wird
        // nichts davon gebraucht.** Datenbank, Billing, Xposed-Anbindung und die
        // Overlay-Fenster kosten Sekunden beim Start; in einem Prozess, der nur einen
        // Service hostet, ist das nicht nur unnoetig, sondern schaedlich: der
        // Prozessmanager des Herstellers raeumt einen so teuren Start wieder ab
        // (beobachtet auf ColorOS: der Prozess starb 478 ms nach dem Binden, ohne Fehler).
        if (isMacAdiProcess()) {
            super<Application>.onCreate()
            return
        }

        // Skriptbarer Trigger fuer den Geraetetest: liegt files/findmy/autotest, laeuft der
        // Anisette-Test einmal und schreibt seinen Bericht ins Log. Damit braucht die Iteration
        // keinen UI-Klick (und keine Koordinaten, die sich mit dem Layout verschieben).
        //
        // **Nicht direkt hier.** Der Test oeffnet CPython und bindet den :macadi-Prozess; im
        // Startfenster von `onCreate` fuehrt das zu "start timeout" (Android killt den Prozess,
        // wenn `bindApplication` laenger als ~10 s braucht). Deshalb verzögert ueber den
        // Main-Looper, wenn der Start durch ist.
        Handler(Looper.getMainLooper()).postDelayed({ maybeRunAnisetteSelfTest() }, 5_000L)

        instance = this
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

    /** Laeuft dieser Prozess nur fuer den emulierten Mac? */
    private fun isMacAdiProcess(): Boolean =
        Application.getProcessName()?.endsWith(MacAdiService.PROCESS_SUFFIX) == true

    override fun onResume(owner: LifecycleOwner) {
        BillingManager.provider.queryPurchases()
        XposedState.isAvailable = XposedServiceHolder.service != null
        XposedState.bluetoothScopeEnabled = XposedServiceHolder.service?.scope?.contains("com.google.android.bluetooth") == true || XposedServiceHolder.service?.scope?.contains("com.android.bluetooth") == true
    }

    override fun onServiceBind(service: XposedService) {
        XposedServiceHolder.service = service
        XposedState.isAvailable = true
        XposedState.bluetoothScopeEnabled = XposedServiceHolder.service?.scope?.contains("com.google.android.bluetooth") == true || XposedServiceHolder.service?.scope?.contains("com.android.bluetooth") == true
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
