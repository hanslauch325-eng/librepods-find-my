package me.kavishdevar.librepods.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider

object XposedState {
    const val VENDOR_ID_HOOK_KEY = "vendor_id_hook"

    var isAvailable: Boolean = false
    var bluetoothScopeEnabled: Boolean = false

    private val _vendorIdHook = MutableStateFlow(false)
    val vendorIdHookFlow: StateFlow<Boolean> = _vendorIdHook.asStateFlow()

    private val _centralTwoWay = MutableStateFlow(false)
    val centralTwoWayFlow: StateFlow<Boolean> = _centralTwoWay.asStateFlow()

    @Volatile
    private var initialized: Boolean = false

    val isVendorIdHookEnabled: Boolean
        get() {
            if (!initialized) refreshRemotePrefs()
            return _vendorIdHook.value
        }

    fun refreshRemotePrefs() {
        runCatching {
            val pref = XposedRemotePrefProvider.create()
            _vendorIdHook.value = pref.getBoolean(VENDOR_ID_HOOK_KEY, false)
            _centralTwoWay.value = centralTwoWayEnabled()
            initialized = true
        }
    }

    fun setVendorIdHook(enabled: Boolean) {
        runCatching {
            XposedRemotePrefProvider.create().putBoolean(VENDOR_ID_HOOK_KEY, enabled)
        }
        initialized = true
        _vendorIdHook.value = enabled
    }

    fun centralTwoWayEnabled(): Boolean = runCatching {
        val prefs = XposedRemotePrefProvider.create()
        prefs.getBoolean(me.kavishdevar.librepods.audio.virtualmic.VoipCapture.CENTRAL, false) &&
            prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false) &&
            prefs.getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)
    }.getOrDefault(false)

    fun setCentralTwoWay(enabled: Boolean): Boolean {
        val key = me.kavishdevar.librepods.audio.virtualmic.VoipCapture.CENTRAL
        val prefs = XposedRemotePrefProvider.create()
        return runCatching {
            if (!enabled) prefs.putBoolean(VirtualMicPrefs.KEY_ENABLED, false)
            prefs.putBoolean(key, enabled)
            prefs.putBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, enabled)
            if (enabled) prefs.putBoolean(VirtualMicPrefs.KEY_ENABLED, true)
            refreshRemotePrefs()
            prefs.getBoolean(key, !enabled) == enabled &&
                _centralTwoWay.value == enabled
        }.getOrDefault(false)
    }
}
