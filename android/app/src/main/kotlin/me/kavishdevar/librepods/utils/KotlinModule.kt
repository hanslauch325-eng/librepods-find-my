package me.kavishdevar.librepods.utils

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.ImageView
import androidx.core.net.toUri
import io.github.libxposed.api.XposedModule
import me.kavishdevar.librepods.audio.virtualmic.AudioRecordHook
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam

private const val TAG = "LibrePodsHook"

/** `BluetoothGatt.AUTHENTICATION_NO_MITM` – der Stack setzt bei Writes standardmäßig 0. */
private const val AUTHENTICATION_NO_MITM = 1

/** Processes of the module's own infrastructure and phone dialers: never get the AudioRecord (virtual mic) hook. */
private val NO_AUDIO_HOOK_PACKAGES = setOf(
    "android",
    "system",
    "me.kavishdevar.librepods",
    "com.android.bluetooth",
    "com.google.android.bluetooth",
    "com.android.settings",
    "com.heytap.mydevices",
    "com.heytap.accessory",
    "com.android.systemui",
    "com.android.launcher",
    "com.oplus.wirelesssettings",
    "com.oplus.melody",
    "com.google.android.settings",
    "com.android.incallui",
    "com.android.dialer",
    "com.google.android.dialer",
    "com.android.phone",
    "com.oplus.dialer",
    "com.coloros.phonemanager"
)

@SuppressLint("DiscouragedApi", "PrivateApi")
class KotlinModule: XposedModule() {
    override fun onSystemServerStarting(param: io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam) {
        me.kavishdevar.librepods.audio.virtualmic.VoipPlaybackRoute.install(this, param.classLoader)
        me.kavishdevar.librepods.xposed.coloros.ColorOsLauncherHide.installInSystemServer(this, param.classLoader)
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "module initialized at :: ${param.processName}")
        log(Log.INFO, TAG, "framework: $frameworkName($frameworkVersionCode) API $apiVersion")
    }

    override fun onPackageReady(param: io.github.libxposed.api.XposedModuleInterface.PackageReadyParam) {
        if (me.kavishdevar.librepods.BuildConfig.DEBUG) {
            me.kavishdevar.librepods.xposed.coloros.ColorOsHooks.install(
                this, param.packageName, param.classLoader
            )
        }
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    override fun onPackageLoaded(param: PackageLoadedParam) {
        log(Log.INFO, TAG, "onPackageLoaded :: ${param.packageName}")

        if (param.packageName == "com.google.android.bluetooth" || param.packageName == "com.android.bluetooth") {
            log(Log.INFO, TAG, "Bluetooth app detected, hooking l2c_fcr_chk_chan_modes")
            try {
                if (param.isFirstPackage) {
                    me.kavishdevar.librepods.audio.virtualmic.CentralVoipMic.install(this)
                    val abi = android.os.Build.SUPPORTED_ABIS.first()
                    val soName = "libfluoride_hooks.so"

                    val candidates = buildList {
                        add("${moduleApplicationInfo.sourceDir}!/lib/$abi/$soName")

                        moduleApplicationInfo.splitSourceDirs?.forEach { split ->
                            add("$split!/lib/$abi/$soName")
                        }
                    }

                    var loaded = false

                    for (path in candidates) {
                        try {
                            log(Log.INFO, TAG, "Trying to load native lib from $path")
                            System.load(path)
                            log(Log.INFO, TAG, "Loaded native lib from $path")
                            loaded = true
                            break
                        } catch (e: Throwable) {
                            log(Log.WARN, TAG, "Failed to load from $path: ${e.message}")
                        }
                    }

                    if (!loaded) {
                        log(Log.ERROR, TAG, "Could not load $soName from base or splits")
                        return
                    }

                    val remotePrefValue = getRemotePreferences("me.kavishdevar.librepods").getBoolean("vendor_id_hook", false)
                    log(Log.INFO, TAG, "sdp hook enabled (remote pref): $remotePrefValue")
                    NativeBridge.setSdpHook(remotePrefValue)
                    log(Log.INFO, TAG, "Native library loaded successfully")
                }
            } catch (e: Exception) {
                log(Log.ERROR, TAG, "Failed to load native library: ${e.message}")
            }

            installFindMyCaseGattAuthHook(param)
        }

        if (param.packageName !in NO_AUDIO_HOOK_PACKAGES) {
            try {
                if (getRemotePreferences("me.kavishdevar.librepods")
                        .getBoolean(me.kavishdevar.librepods.audio.virtualmic.VoipCapture.CENTRAL, false)) return
                val audioHook = AudioRecordHook(this)
                audioHook.install()
                audioHook.installCallModeSpoof()
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "failed to install the virtual mic hooks in ${param.packageName}: ${t.message}")
            }
        }

        if (param.packageName == "com.google.android.settings") {
            hookSettingsController(param, "com.google.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }

        if (param.packageName == "com.android.settings") {
            hookSettingsController(param, "com.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }
    }

    private fun hookSettingsController(param: PackageLoadedParam, className: String) {
        log(Log.INFO, TAG, "Settings app detected, hooking Bluetooth icon handling")
        try {
            val headerControllerClass = Class.forName(className, false, param.defaultClassLoader)
            val updateIconMethod = headerControllerClass.getDeclaredMethod(
                "updateIcon",
                ImageView::class.java,
                String::class.java
            )

            hook(updateIconMethod).intercept { chain ->
                try {
                    log(Log.INFO, TAG, "Bluetooth icon hook called with args: ${chain.args.joinToString(", ")}")
                    val imageView = chain.args[0] as? ImageView
                    val iconUri = chain.args[1] as? String

                    if (imageView == null || iconUri == null) {
                        return@intercept chain.proceed()
                    }

                    val uri = iconUri.toUri()
                    if (!uri.toString().startsWith("android.resource://me.kavishdevar.librepods")) {
                        return@intercept chain.proceed()
                    }

                    log(Log.INFO, TAG, "Handling AirPods icon URI: $uri")

                    Handler(Looper.getMainLooper()).post {
                        try {
                            val context = imageView.context
                            val packageName = uri.authority ?: return@post
                            val packageContext = context.createPackageContext(
                                packageName,
                                Context.CONTEXT_IGNORE_SECURITY
                            )

                            val resPath = uri.pathSegments
                            if (resPath.size >= 2 && resPath[0] == "drawable") {
                                val resourceName = resPath[1]
                                val resourceId = packageContext.resources.getIdentifier(
                                    resourceName, "drawable", packageName
                                )

                                if (resourceId != 0) {
                                    val drawable = packageContext.resources.getDrawable(
                                        resourceId, packageContext.theme
                                    )
                                    imageView.setImageDrawable(drawable)
                                    imageView.alpha = 1.0f
                                    log(Log.INFO, TAG, "Successfully loaded icon from resource: $resourceName")
                                } else {
                                    log(Log.ERROR, TAG, "Resource not found: $resourceName")
                                }
                            }
                        } catch (e: Exception) {
                            log(Log.ERROR, TAG, "Error loading resource from URI $uri: ${e.message}")
                        }
                    }
                    null
                } catch (e: Exception) {
                    log(Log.ERROR, TAG, "Error in Bluetooth icon hook: ${e.message}")
                    chain.proceed()
                }
            }

            log(Log.INFO, TAG, "Successfully hooked updateIcon method in Bluetooth settings")
        } catch (e: Exception) {
            log(Log.ERROR, TAG, "Failed to hook Bluetooth icon handler: ${e.message}")
        }
    }

    /**
     * Erzwingt beim GATT-Schreiben an das Find-My-Case `AUTHENTICATION_NO_MITM`.
     *
     * `BluetoothGatt` sendet Writes mit `authReq = 0`. Fluoride prüft dann die Link-Sicherheit
     * nicht und schickt die ATT-PDU unverschlüsselt – ein FMNA-Accessory akzeptiert das nie,
     * und der Stack fordert von sich aus keine Verschlüsselung an. Mit `authReq = 1` läuft der
     * Write über `gatt_security_check_start()`: ohne bekannten LTK stößt das ein SMP-Pairing
     * an (`btsmp` 0x01), mit bekanntem LTK `HCI_LE_Enable_Encryption` (0x2019).
     *
     * Die Verschlüsselung gilt danach für die gesamte ACL-Verbindung – der eigentliche
     * Nutzdaten-Write geht also automatisch verschlüsselt über die Luft.
     */
    private fun installFindMyCaseGattAuthHook(param: PackageLoadedParam) {
        try {
            val gattServiceClass = Class.forName(
                "com.android.bluetooth.gatt.GattService",
                false,
                param.defaultClassLoader
            )

            var hooked = 0
            for (methodName in listOf("writeCharacteristic", "writeDescriptor")) {
                for (method in gattServiceClass.declaredMethods.filter { it.name == methodName }) {
                    hook(method).intercept { chain ->
                        val args = chain.args
                        // On this Android build the binder method carries BluetoothDevice,
                        // not a String address. Keep the String fallback for other builds.
                        val device = args.firstOrNull { it is BluetoothDevice } as? BluetoothDevice
                        val address = device?.address ?: (args.firstOrNull { it is String } as? String)
                        // `authReq` stands directly before the byte[] value on this build.
                        val valueIndex = args.indexOfFirst { it is ByteArray }

                        // Diagnose every call without exposing the LTK.
                        val dump = args.mapIndexed { index, arg ->
                            "$index:${arg?.javaClass?.simpleName ?: "null"}=$arg"
                        }.joinToString(", ")
                        hookLog("${method.name}(${args.size}) addr=$address -> $dump")

                        val ownerAddress = address != null && isOwnerAddress(address)
                        hookLog("owner slot match=$ownerAddress for ${method.name}")
                        // `authReq` stands directly before the byte[] value on this build:
                        // writeDescriptor(5): (cb, dev, handle, authReq, value) -> valueIndex=4, authIndex=3
                        // writeCharacteristic(6): (cb, dev, handle, writeType, authReq, value) -> valueIndex=5, authIndex=4
                        val authIndex = when {
                            valueIndex > 0 && args[valueIndex - 1] is Int -> valueIndex - 1
                            args.size > 3 && args[3] is Int -> 3
                            else -> -1
                        }
                        val forwardedArgs: Array<Any?>? = if (ownerAddress && authIndex >= 0) {
                            // Do not mutate the framework-owned argument list. Some Binder
                            // wrappers restart the Bluetooth process when it is mutated.
                            args.toTypedArray().also { it[authIndex] = AUTHENTICATION_NO_MITM }
                        } else {
                            null
                        }
                        if (forwardedArgs != null) {
                            hookLog("forced AUTHENTICATION_NO_MITM for $address (${method.name}) index=$authIndex")
                        }

                        if (forwardedArgs != null) chain.proceed(forwardedArgs) else chain.proceed()
                    }
                    hooked++
                }
            }

            hookLog("GATT auth hook installed on $hooked method(s) for configured owner slots")
        } catch (t: Throwable) {
            hookLog("failed to install GATT auth hook: ${t.message}")
        }
    }

    private fun isOwnerAddress(address: String): Boolean {
        val config = OwnerConfigStore.read() ?: return false
        return config.publicMac.equals(address, ignoreCase = true) ||
            config.randomMac.equals(address, ignoreCase = true)
    }
}


object NativeBridge {
    external fun setSdpHook(enabled: Boolean)
}

/**
 * Logkanal für den Bluetooth-Prozess.
 *
 * Weder die Modul-eigene `log()`-Ausgabe noch `android.util.Log` tauchen auf diesem Gerät im
 * Framework-Log bzw. in logcat auf. Der Modul-Code läuft dort aber als uid 1002 (bluetooth)
 * und darf deshalb in `/data/misc/bluetooth` schreiben – dorthin gehen die Hook-Meldungen.
 */
internal fun hookLog(message: String) {
    val line = "${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())} $message\n"
    try {
        java.io.File("/data/misc/bluetooth/librepods_hook.log").appendText(line)
    } catch (_: Throwable) {
        // Kein Schreibrecht: dann bleibt nur logcat.
    }
    Log.i(TAG, message)
}
