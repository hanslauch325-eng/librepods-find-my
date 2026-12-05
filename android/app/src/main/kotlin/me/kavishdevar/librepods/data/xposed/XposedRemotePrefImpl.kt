package me.kavishdevar.librepods.data.xposed

import android.content.Context
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.utils.XposedServiceHolder

class XposedRemotePrefImpl: XposedRemotePref {
    private fun getAppPrefs() =
        LibrePodsApplication.instance?.getSharedPreferences("me.kavishdevar.librepods_preferences", Context.MODE_PRIVATE)

    override fun isAvailable(): Boolean {
        return true
    }

    override fun getBoolean(key: String, def: Boolean): Boolean {
        val s = XposedServiceHolder.service
        if (s != null) {
            return s.getRemotePreferences("me.kavishdevar.librepods").getBoolean(key, def)
        }
        return getAppPrefs()?.getBoolean(key, def) ?: def
    }

    override fun putBoolean(key: String, value: Boolean) {
        val s = XposedServiceHolder.service
        if (s != null) {
            try {
                s.getRemotePreferences("me.kavishdevar.librepods").edit().putBoolean(key, value).apply()
            } catch (_: Throwable) {}
        }
        getAppPrefs()?.edit()?.putBoolean(key, value)?.apply()
    }

    override fun getStringSet(key: String, def: Set<String>): Set<String> {
        val s = XposedServiceHolder.service
        val raw = if (s != null) {
            try {
                s.getRemotePreferences("me.kavishdevar.librepods").getString(key, null)
            } catch (_: Throwable) {
                null
            }
        } else {
            getAppPrefs()?.getString(key, null)
        } ?: getAppPrefs()?.getString(key, null) ?: return def

        if (raw.isEmpty()) return emptySet()
        return raw.split(",").toSet()
    }

    override fun putStringSet(key: String, value: Set<String>) {
        val raw = value.joinToString(",")
        val s = XposedServiceHolder.service
        if (s != null) {
            try {
                s.getRemotePreferences("me.kavishdevar.librepods").edit().putString(key, raw).apply()
            } catch (_: Throwable) {}
        }
        getAppPrefs()?.edit()?.putString(key, raw)?.apply()
    }
}
