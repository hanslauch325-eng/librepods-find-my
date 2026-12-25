package me.kavishdevar.librepods.utils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import me.kavishdevar.librepods.xposed.coloros.PREFS
import me.kavishdevar.librepods.xposed.coloros.SETTINGS_SAVED_TOAST_ENABLED

/**
 * Centralized, debounced "Settings saved" toast feedback used across LibrePods,
 * the ColorOS 17 fallback UI, and the native ColorOS control bridge.
 */
object SettingsSavedToast {
    private const val TAG = "SettingsSavedToast"
    private const val LOCAL_PREFS = "librepods_coloros_ui"

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var enabledCache: Boolean? = null
    @Volatile
    private var activeToast: Toast? = null
    @Volatile
    private var lastShownElapsedMs: Long = 0L

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        isEnabled(ctx)
    }

    fun isEnabled(context: Context? = null): Boolean {
        enabledCache?.let { return it }
        val ctx = context?.applicationContext ?: appContext ?: return true
        val stored = ctx.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .getBoolean(SETTINGS_SAVED_TOAST_ENABLED, true)
        enabledCache = stored
        return stored
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext
        appContext = ctx
        enabledCache = enabled
        ctx.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(SETTINGS_SAVED_TOAST_ENABLED, enabled)
            .apply()
        if (!enabled) {
            mainHandler.post {
                runCatching { activeToast?.cancel() }
            }
        }
        runCatching {
            val service = XposedServiceHolder.bindings.value ?: return@runCatching
            service.getRemotePreferences(PREFS)
                .edit()
                .putBoolean(SETTINGS_SAVED_TOAST_ENABLED, enabled)
                .commit()
        }.onFailure { Log.w(TAG, "Could not sync settings_saved_toast_enabled to RemotePreferences", it) }
    }

    fun show(context: Context? = null) {
        val ctx = context?.applicationContext ?: appContext ?: return
        if (!isEnabled(ctx)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastShownElapsedMs < 350L) return
        lastShownElapsedMs = now
        mainHandler.post {
            if (!isEnabled(ctx)) return@post
            runCatching {
                activeToast?.cancel()
                val toast = Toast.makeText(ctx, "Settings saved", Toast.LENGTH_SHORT)
                activeToast = toast
                toast.show()
            }
        }
    }
}
