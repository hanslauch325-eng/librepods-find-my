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
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam

private const val TAG = "LibrePodsHook"

/** `BluetoothGatt.AUTHENTICATION_NO_MITM` — the stack defaults to 0 for writes. */
private const val AUTHENTICATION_NO_MITM = 1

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
        me.kavishdevar.librepods.xposed.coloros.ColorOsHooks.install(
            this, param.packageName, param.classLoader
        )
        me.kavishdevar.librepods.xposed.findhub.FindHubHooks.install(
            this, param.packageName, param.classLoader
        )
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
     * Forces `AUTHENTICATION_NO_MITM` for GATT writes to the Find My case.
     *
     * `BluetoothGatt` sends writes with `authReq = 0`. Fluoride then skips the link security
     * check and transmits the ATT PDU unencrypted — an FMNA accessory never accepts that,
     * and the stack does not request encryption on its own. With `authReq = 1`, the write
     * goes through `gatt_security_check_start()`: without a known LTK this triggers SMP
     * pairing (`btsmp` 0x01); with a known LTK it sends `HCI_LE_Enable_Encryption` (0x2019).
     *
     * Encryption then applies to the entire ACL connection, so the actual payload write
     * is automatically sent encrypted over the air.
     */
    private fun installFindMyCaseGattAuthHook(param: PackageLoadedParam) {
        try {
            val gattServiceClass = Class.forName(
                "com.android.bluetooth.gatt.GattService",
                false,
                param.defaultClassLoader
            )

            var hooked = 0
            val mainPrefs = getRemotePreferences("me.kavishdevar.librepods")
            for (methodName in listOf("writeCharacteristic", "writeDescriptor")) {
                for (method in gattServiceClass.declaredMethods.filter { it.name == methodName }) {
                    hook(method).intercept { chain ->
                        if (!runCatching { mainPrefs.getBoolean("vendor_id_hook", false) }.getOrDefault(false)) {
                            return@intercept chain.proceed()
                        }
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
 * Logging channel for the Bluetooth process.
 *
 * Neither the module's own `log()` output nor `android.util.Log` shows up in the framework
 * log or logcat on this device. However, the module code runs there as uid 1002 (bluetooth)
 * and is therefore permitted to write to `/data/misc/bluetooth` — hook messages go there.
 */
internal fun hookLog(message: String) {
    val line = "${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())} $message\n"
    try {
        java.io.File("/data/misc/bluetooth/librepods_hook.log").appendText(line)
    } catch (_: Throwable) {
        // No write permission: fall back to logcat only.
    }
    Log.i(TAG, message)
}
