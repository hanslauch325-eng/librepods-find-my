// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.utils.XposedServiceHolder

internal suspend fun sendColorOsMock(context: Context): Boolean = withContext(Dispatchers.IO) {
    val service = XposedServiceHolder.service ?: return@withContext false
    runCatching {
        val state = ColorOsPodsState(
            "AirPods Pro 3", "02:4C:00:00:03:01", true, 92, 88, 75,
            false, false, false, 2, inEar = true
        )
        service.getRemotePreferences(PREFS).edit()
            .putString(REQUEST, state.encode(System.currentTimeMillis())).commit()
    }.onFailure { Log.w("LibrePodsHook", "ColorOS mock failed", it) }.getOrDefault(false)
}
