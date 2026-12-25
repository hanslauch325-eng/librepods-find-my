// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.widget.ImageView
import java.lang.reflect.Method
import java.util.zip.ZipFile

internal class ColorOsPoster(private val host: ColorOsHost) {
    private val macRegex = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    private val poster by lazy {
        runCatching {
            ZipFile(host.module.moduleApplicationInfo.sourceDir).use { apk ->
                val entry = apk.getEntry("res/drawable-nodpi-v4/img_airpods_pro_3_detail.png")
                    ?: apk.entries().asSequence().firstOrNull { it.name.endsWith("img_airpods_pro_3_detail.png") }
                    ?: return@use null
                apk.getInputStream(entry).use { BitmapFactory.decodeStream(it) }
            }
        }.onFailure { Log.w(TAG, "Failed to decode AirPods Pro 3 poster", it) }.getOrNull()
    }

    private fun resolveAddress(activity: Activity): String? {
        val intent = activity.intent
        if (intent != null) {
            for (key in listOf("address", "device_mac", "device_mac_info", "mac", "bluetooth_address", "extra_address")) {
                val v = intent.getStringExtra(key)
                if (!v.isNullOrBlank()) return v
            }
            @Suppress("DEPRECATION")
            val extras = intent.extras
            if (extras != null) {
                for (key in extras.keySet()) {
                    val v = runCatching { extras.get(key) }.getOrNull() ?: continue
                    if (v is BluetoothDevice && !v.address.isNullOrBlank()) return v.address
                    if (v is String && macRegex.matches(v.trim())) return v.trim()
                }
            }
        }
        // Fallback: inspect activity fields for a BluetoothDevice or MAC string, then active LibrePods state
        runCatching {
            for (f in activity.javaClass.declaredFields) {
                if (f.type == BluetoothDevice::class.java) {
                    f.isAccessible = true
                    val dev = f.get(activity) as? BluetoothDevice
                    if (!dev?.address.isNullOrBlank()) return dev!!.address
                }
            }
        }
        return host.active()?.state?.macAddress
    }

    private fun applyPro3Poster(activity: Activity, getter: Method): Boolean {
        val address = resolveAddress(activity) ?: return false
        if (!host.isPro3(address)) return false
        val bmp = poster ?: return false
        val image = runCatching { host.module.getInvoker(getter).invoke(activity) as? ImageView }.getOrNull()
            ?: return false
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        image.setImageBitmap(bmp)
        image.post {
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            image.setImageBitmap(bmp)
        }
        return true
    }

    fun install() {
        runCatching {
            val page = host.loader.loadClass("com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingActivity")
            val getter = page.getDeclaredMethod("getImgPoster").apply { isAccessible = true }
            val update = page.getDeclaredMethod("showAirpodsPosterFromDeviceModel", String::class.java)
            host.module.hook(update).intercept { chain ->
                val replaced = runCatching {
                    val activity = chain.thisObject as Activity
                    if (applyPro3Poster(activity, getter)) {
                        Log.i(TAG, "AirPods Pro 3 poster applied")
                        true
                    } else false
                }.onFailure { Log.w(TAG, "Using native poster", it) }.getOrDefault(false)
                if (replaced) null else chain.proceed()
            }

            // When launched from the native bottom popup's Settings button, intent extras or poster
            // binding order can differ; enforce the Pro 3 poster on onCreate/onResume as well.
            for (lifecycle in listOf(
                runCatching { page.getDeclaredMethod("onCreate", Bundle::class.java) }.getOrNull(),
                runCatching { page.getDeclaredMethod("onResume") }.getOrNull()
            ).filterNotNull()) {
                host.module.hook(lifecycle).intercept { chain ->
                    val res = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        runCatching { applyPro3Poster(activity, getter) }
                        host.main.postDelayed({ runCatching { applyPro3Poster(activity, getter) } }, 250L)
                        host.main.postDelayed({ runCatching { applyPro3Poster(activity, getter) } }, 700L)
                    }
                    res
                }
            }
        }.onFailure { Log.d(TAG, "MyDevices poster unavailable", it) }
    }
}
