// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.app.Activity
import android.graphics.BitmapFactory
import android.util.Log
import android.widget.ImageView
import java.util.zip.ZipFile

internal class ColorOsPoster(private val host: ColorOsHost) {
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

    fun install() {
        runCatching {
            val page = host.loader.loadClass("com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingActivity")
            val getter = page.getDeclaredMethod("getImgPoster").apply { isAccessible = true }
            val update = page.getDeclaredMethod("showAirpodsPosterFromDeviceModel", String::class.java)
            host.module.hook(update).intercept { chain ->
                val replaced = runCatching {
                    val activity = chain.thisObject as Activity
                    val address = activity.intent.getStringExtra("address") ?: return@runCatching false
                    if (!host.isPro3(address)) return@runCatching false
                    val image = host.module.getInvoker(getter).invoke(activity) as ImageView
                    image.scaleType = ImageView.ScaleType.FIT_CENTER
                    image.setImageBitmap(poster ?: return@runCatching false)
                    Log.i(TAG, "AirPods Pro 3 poster applied")
                    true
                }.onFailure { Log.w(TAG, "Using native poster", it) }.getOrDefault(false)
                if (replaced) null else chain.proceed()
            }
        }.onFailure { Log.d(TAG, "MyDevices poster unavailable", it) }
    }
}
