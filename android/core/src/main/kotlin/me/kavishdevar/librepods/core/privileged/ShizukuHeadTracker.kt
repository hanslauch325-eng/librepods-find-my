/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/
package me.kavishdevar.librepods.core.privileged

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bridges LibrePods' already-decoded AirPods head-tracking data into a
 * real, OS-native head-tracked spatial-audio pipeline on Oplus/ColorOS
 * devices, via a virtual uhid device created by [HeadTrackerUserService],
 * which Shizuku launches with shell's identity/privilege.
 *
 * EXPERIMENTAL. Requires Shizuku (installed, running, authorized for this
 * app) - no root. See HEADTRACKING_FORK_NOTES.md for background, how the
 * technique works, and known uncertainties.
 *
 * Communicates over Binder via Shizuku's UserService mechanism - NOT a raw
 * Unix domain socket. That distinction matters: this device's SELinux
 * policy denies `unix_stream_socket connectto` between the `untrusted_app`
 * and `shell` domains in both directions (confirmed via audit log this
 * session), which is why an earlier exec()+LocalSocket design didn't
 * work. Binder IPC crosses that same boundary fine - it's how Shizuku's
 * own app<->shell communication already works.
 */
object ShizukuHeadTracker {
    private const val TAG = "ShizukuHeadTracker"

    /** Set by the app's head tracking controller; gates [sendPose]. */
    @Volatile
    var enabled: Boolean = false

    /**
     * Optional Apple-style bleed-to-zero recentering of the pose (see TempestRecenter). Set by the
     * app's head tracking controller from the `spatial_head_tracking_apple_recenter` preference.
     */
    @Volatile
    var appleRecenter: Boolean = false

    /**
     * Use the old sensor-frame head basis instead of the gravity-aligned HeadFrame (A/B switch).
     * Set by the app's head tracking controller from `spatial_head_tracking_legacy_frame`.
     */
    @Volatile
    var legacyFrame: Boolean = HeadFrame.LEGACY_FRAME_DEFAULT

    /**
     * Mirror the fixed ear axis (flips pitch and roll) when the left / right bud is primary. Set by
     * the app's head tracking controller from `spatial_head_tracking_mirror_ear_left` / `_right`.
     */
    @Volatile
    var mirrorEarLeft: Boolean = false

    @Volatile
    var mirrorEarRight: Boolean = false

    @Volatile
    private var service: IHeadTrackerService? = null

    @Volatile
    private var connection: ServiceConnection? = null

    private val _connected = MutableStateFlow(false)

    /** True between a successful [start] and [shutdown] or the privileged process dying. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private var lastSendFailureLog = 0L

    fun isRootAvailable(): Boolean = PrivilegedShell.isRootAvailable()

    fun isShizukuAvailable(): Boolean = PrivilegedShell.isShizukuRunning()

    fun hasPermission(): Boolean = PrivilegedShell.hasShizukuPermission()

    fun requestPermission(requestCode: Int) {
        PrivilegedShell.requestShizukuPermission(requestCode)
    }

    fun grantWriteSecureSettingsViaShizuku(context: Context) {
        PrivilegedShell.grantPermission(
            context = context,
            permission = android.Manifest.permission.WRITE_SECURE_SETTINGS,
            allowRootFallback = true
        )
    }

    private val initializedMetadataMacs = java.util.Collections.synchronizedSet(HashSet<String>())

    @Synchronized
    fun ensureBound(context: Context): Boolean {
        if (!hasPermission()) return false
        if (service?.asBinder()?.isBinderAlive == true) return true
        if (connection != null) unbind(context)
        return bindBlocking(context)
    }

    fun setBluetoothMetadata(context: Context, macAddress: String, key: Int, value: ByteArray): Boolean {
        if (!ensureBound(context)) return false
        return try {
            val res = service?.setBluetoothMetadata(macAddress, key, value) ?: false
            Log.d(TAG, "HeadTrackerUserService setBluetoothMetadata key=$key mac=$macAddress -> $res")
            res
        } catch (t: Throwable) {
            Log.e(TAG, "setBluetoothMetadata failed for mac=$macAddress key=$key", t)
            false
        }
    }

    /**
     * Pushes AirPods L/R/Case battery levels and charging flags into Android's native
     * `BluetoothDevice` untethered headset metadata (keys 6, 10–15, 17–19) via Shizuku's
     * `BLUETOOTH_PRIVILEGED` permission — no Root required.
     */
    fun syncAirPodsBatteryMetadata(
        context: Context,
        macAddress: String,
        left: Int,
        leftCharging: Boolean,
        right: Int,
        rightCharging: Boolean,
        caseLevel: Int,
        caseCharging: Boolean
    ): Boolean {
        if (!ensureBound(context)) return false
        val svc = service ?: return false
        val mac = macAddress.uppercase()
        return try {
            if (mac !in initializedMetadataMacs) {
                val headset = svc.setBluetoothMetadata(mac, 6, "true".toByteArray())
                val type = svc.setBluetoothMetadata(mac, 17, "Untethered Headset".toByteArray())
                if (!headset || !type) return false
                initializedMetadataMacs.add(mac)
            }
            val validBuds = listOf(left, right).filter { it in 0..100 }
            val mainBattery = if (validBuds.isNotEmpty()) validBuds.min() else caseLevel.takeIf { it in 0..100 } ?: -1
            val mainCharging = (left in 0..100 && leftCharging) || (right in 0..100 && rightCharging)

            val okL = svc.setBluetoothMetadata(mac, 10, (if (left in 0..100) left else -1).toString().toByteArray())
            val okR = svc.setBluetoothMetadata(mac, 11, (if (right in 0..100) right else -1).toString().toByteArray())
            val okC = svc.setBluetoothMetadata(mac, 12, (if (caseLevel in 0..100) caseLevel else -1).toString().toByteArray())
            val chgL = svc.setBluetoothMetadata(mac, 13, (left in 0..100 && leftCharging).toString().toByteArray())
            val chgR = svc.setBluetoothMetadata(mac, 14, (right in 0..100 && rightCharging).toString().toByteArray())
            val chgC = svc.setBluetoothMetadata(mac, 15, (caseLevel in 0..100 && caseCharging).toString().toByteArray())
            val okMain = svc.setBluetoothMetadata(mac, 18, mainBattery.toString().toByteArray())
            val chgMain = svc.setBluetoothMetadata(mac, 19, mainCharging.toString().toByteArray())
            val ok = okL && okR && okC && okMain && chgL && chgR && chgC && chgMain
            Log.i(TAG, "Shizuku BT battery metadata sync mac=$mac L=$left R=$right C=$caseLevel main=$mainBattery -> ok=$ok")
            ok
        } catch (t: Throwable) {
            Log.e(TAG, "syncAirPodsBatteryMetadata failed for $mac", t)
            false
        }
    }

    fun getBluetoothMetadata(context: Context, macAddress: String, key: Int): ByteArray? {
        ensureBound(context)
        return try {
            service?.getBluetoothMetadata(macAddress, key)
        } catch (t: Throwable) {
            Log.e(TAG, "getBluetoothMetadata failed for mac=$macAddress key=$key", t)
            null
        }
    }

    fun setConnectionPolicy(context: Context, macAddress: String, profile: Int, policy: Int): Boolean {
        if (!ensureBound(context)) return false
        return try {
            service?.setConnectionPolicy(macAddress, profile, policy) ?: false
        } catch (t: Throwable) {
            Log.e(TAG, "setConnectionPolicy failed for mac=$macAddress profile=$profile", t)
            false
        }
    }

    @Synchronized
    fun start(context: Context, mac: String): Boolean {
        if (!hasPermission()) {
            Log.w(TAG, "start() called without Shizuku permission")
            return false
        }

        if (connection != null) shutdown(context) else removeStale(context)

        if (!bindBlocking(context)) {
            Log.e(TAG, "failed to bind HeadTrackerUserService")
            return false
        }

        val ok = try {
            service?.start(mac) ?: false
        } catch (t: Throwable) {
            Log.e(TAG, "service.start() threw", t)
            false
        }
        Log.i(TAG, "service.start($mac) -> $ok")
        _connected.value = ok && service != null
        return _connected.value
    }

    fun sendPose(rx: Int, ry: Int, rz: Int, vx: Int = 0, vy: Int = 0, vz: Int = 0, discontinuity: Int = 1) {
        if (!enabled) return
        try {
            service?.sendPose(rx, ry, rz, vx, vy, vz, discontinuity)
        } catch (t: Throwable) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastSendFailureLog >= 1000) {
                lastSendFailureLog = now
                Log.w(TAG, "sendPose failed: $t")
            }
        }
    }

    fun stop() {
        try {
            service?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "stop() threw", t)
        }
    }

    /** Fully tears down the uhid device and unbinds/kills the privileged process. */
    @Synchronized
    fun shutdown(context: Context) {
        try {
            service?.destroy()
        } catch (_: Throwable) {
            // expected: destroy() calls exitProcess() on the other side,
            // which usually tears down the Binder connection before a
            // reply can be sent.
        }
        unbind(context)
    }

    private val callbackLock = Any()

    private fun bindBlocking(context: Context, timeoutMs: Long = 5000): Boolean {
        val latch = CountDownLatch(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                synchronized(callbackLock) {
                    if (connection !== this) return
                    if (binder?.isBinderAlive == true) service = IHeadTrackerService.Stub.asInterface(binder)
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(callbackLock) {
                    if (connection !== this) return
                    enabled = false
                    service = null
                    initializedMetadataMacs.clear()
                    _connected.value = false
                    latch.countDown()
                }
            }
        }
        connection = conn

        return try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, HeadTrackerUserService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("headtracker")
                .version(1)

            Shizuku.bindUserService(args, conn)
            val ready = latch.await(timeoutMs, TimeUnit.MILLISECONDS) &&
                connection === conn && service?.asBinder()?.isBinderAlive == true
            if (!ready && connection === conn) unbind(context)
            ready
        } catch (t: Throwable) {
            if (connection === conn) unbind(context)
            if (t is InterruptedException) Thread.currentThread().interrupt()
            Log.e(TAG, "bindUserService failed", t)
            false
        }
    }

    private fun unbind(context: Context) {
        val conn = synchronized(callbackLock) {
            val current = connection ?: return
            connection = null
            service = null
            initializedMetadataMacs.clear()
            _connected.value = false
            current
        }
        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, HeadTrackerUserService::class.java.name)
            )
            Shizuku.unbindUserService(args, conn, true)
        } catch (t: Throwable) {
            Log.w(TAG, "unbindUserService failed", t)
        }

    }

    /** Asks Shizuku to kill any HeadTrackerUserService process, bound or not. */
    private fun removeStale(context: Context) {
        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, HeadTrackerUserService::class.java.name)
            )
            Shizuku.unbindUserService(args, null, true)
        } catch (t: Throwable) {
            Log.w(TAG, "removing stale UserService failed", t)
        }
    }
}
