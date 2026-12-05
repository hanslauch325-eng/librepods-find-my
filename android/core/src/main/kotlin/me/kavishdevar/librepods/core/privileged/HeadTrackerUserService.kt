/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/
package me.kavishdevar.librepods.core.privileged

import android.util.Log

/**
 * Shizuku UserService implementation: Shizuku launches this class in its
 * own process with shell's identity/privilege (the same way it launches
 * its own server), using the app's own installed APK - no separate
 * privileged APK needed for this feature. The app binds this via
 * `Shizuku.bindUserService()` and talks to it over Binder from then on,
 * which is what actually works: Binder crosses the untrusted_app<->shell
 * SELinux boundary (confirmed - Shizuku's own plumbing depends on it);
 * raw Unix domain sockets between those two domains do not (confirmed via
 * SELinux audit log this session in both directions - see
 * HEADTRACKING_FORK_NOTES.md). This replaces an earlier design that tried
 * a separate process + LocalSocket, which hit that wall.
 *
 * Shizuku's UserService convention expects a no-argument constructor.
 */
class HeadTrackerUserService : IHeadTrackerService.Stub() {
    private val tracker = UhidHeadTracker()
    private var eventReaderThread: Thread? = null

    // Shizuku does not reliably reap an earlier instance of this process after the app is reinstalled
    // or killed; a stale one keeps its own uhid sensor registered next to ours.
    private fun killStaleSiblings() {
        try {
            val self = android.os.Process.myPid()
            val name = java.io.File("/proc/self/cmdline").readText()
            java.io.File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == self) return@forEach
                val other = try { java.io.File(dir, "cmdline").readText() } catch (_: Throwable) { return@forEach }
                if (other == name) {
                    Log.i(TAG, "killing stale sibling pid=$pid")
                    android.os.Process.killProcess(pid)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "killStaleSiblings failed", t)
        }
    }

    override fun start(mac: String): Boolean {
        Log.i(TAG, "start(mac=$mac)")
        killStaleSiblings()
        val ok = tracker.create(macTag = mac.replace(":", "").uppercase())
        if (ok) {
            eventReaderThread = Thread({
                while (true) {
                    val type = tracker.readEventBlocking()
                    if (type == -1) break
                }
            }, "uhid-event-reader").apply { isDaemon = true; start() }
        }
        return ok
    }

    override fun sendPose(rx: Int, ry: Int, rz: Int, vx: Int, vy: Int, vz: Int, discontinuity: Int) {
        tracker.sendPose(rx, ry, rz, vx, vy, vz, discontinuity)
    }

    private val systemContext: android.content.Context by lazy {
        try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentActivityThreadMethod = activityThreadClass.getMethod("currentActivityThread")
            var activityThread = currentActivityThreadMethod.invoke(null)
            if (activityThread == null) {
                if (android.os.Looper.myLooper() == null) android.os.Looper.prepare()
                val systemMainMethod = activityThreadClass.getMethod("systemMain")
                activityThread = systemMainMethod.invoke(null)
            }
            val getSystemContextMethod = activityThreadClass.getMethod("getSystemContext")
            getSystemContextMethod.invoke(activityThread) as android.content.Context
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to get systemContext", t)
            throw t
        }
    }

    private val shellAttributionSource: android.content.AttributionSource by lazy {
        val builderClass = Class.forName("android.content.AttributionSource\$Builder")
        val builderCtor = builderClass.getConstructor(Int::class.javaPrimitiveType)
        val builderInstance = builderCtor.newInstance(2000)

        val setPackageMethod = builderClass.getMethod("setPackageName", String::class.java)
        setPackageMethod.invoke(builderInstance, "com.android.shell")

        val buildMethod = builderClass.getMethod("build")
        buildMethod.invoke(builderInstance) as android.content.AttributionSource
    }

    override fun setBluetoothMetadata(macAddress: String, key: Int, value: ByteArray): Boolean {
        return try {
            val bm = systemContext.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            val adapter = bm?.adapter ?: return false
            val device = adapter.getRemoteDevice(macAddress)

            val serviceManagerClass = Class.forName("android.os.ServiceManager")
            val getServiceMethod = serviceManagerClass.getMethod("getService", String::class.java)
            val rawBinder = getServiceMethod.invoke(null, "bluetooth") as? android.os.IBinder ?: return false

            val iBluetoothStubClass = Class.forName("android.bluetooth.IBluetooth\$Stub")
            val asInterfaceMethod = iBluetoothStubClass.getMethod("asInterface", android.os.IBinder::class.java)
            val iBluetoothInstance = asInterfaceMethod.invoke(null, rawBinder) ?: return false

            val setMetadataMethod = iBluetoothInstance.javaClass.getMethod(
                "setMetadata",
                android.bluetooth.BluetoothDevice::class.java,
                Int::class.javaPrimitiveType,
                ByteArray::class.java,
                android.content.AttributionSource::class.java
            )
            setMetadataMethod.isAccessible = true
            val res = setMetadataMethod.invoke(iBluetoothInstance, device, key, value, shellAttributionSource) as? Boolean ?: false
            Log.i(TAG, "HeadTrackerUserService setBluetoothMetadata key=$key mac=$macAddress -> $res")
            res
        } catch (t: Throwable) {
            Log.e(TAG, "Error in setBluetoothMetadata", t)
            false
        }
    }

    override fun getBluetoothMetadata(macAddress: String, key: Int): ByteArray? {
        return try {
            val bm = systemContext.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            val adapter = bm?.adapter ?: return null
            val device = adapter.getRemoteDevice(macAddress)
            val getMetadataMethod = device.javaClass.getMethod("getMetadata", Int::class.javaPrimitiveType)
            getMetadataMethod.invoke(device, key) as? ByteArray
        } catch (t: Throwable) {
            Log.e(TAG, "Error in getBluetoothMetadata", t)
            null
        }
    }

    override fun setConnectionPolicy(macAddress: String, profile: Int, policy: Int): Boolean {
        return try {
            val bm = systemContext.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            val adapter = bm?.adapter ?: return false
            val device = adapter.getRemoteDevice(macAddress)
            adapter.getProfileProxy(systemContext, object : android.bluetooth.BluetoothProfile.ServiceListener {
                override fun onServiceConnected(p: Int, proxy: android.bluetooth.BluetoothProfile) {
                    if (p != profile) return
                    try {
                        val setPolicyMethod = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            android.bluetooth.BluetoothDevice::class.java,
                            Int::class.javaPrimitiveType
                        )
                        setPolicyMethod.invoke(proxy, device, policy)
                        Log.i(TAG, "HeadTrackerUserService setConnectionPolicy profile=$profile policy=$policy")

                        if (policy == 100) {
                            try {
                                val connectMethod = proxy.javaClass.getMethod(
                                    "connect",
                                    android.bluetooth.BluetoothDevice::class.java
                                )
                                connectMethod.invoke(proxy, device)
                                Log.i(TAG, "HeadTrackerUserService auto-connected profile=$profile mac=$macAddress")
                            } catch (_: Throwable) {}
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed setConnectionPolicy", t)
                    } finally {
                        adapter.closeProfileProxy(profile, proxy)
                    }
                }
                override fun onServiceDisconnected(p: Int) {}
            }, profile)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Error in setConnectionPolicy", t)
            false
        }
    }

    override fun stop() {
        Log.i(TAG, "stop()")
        tracker.destroy()
        eventReaderThread?.interrupt()
        eventReaderThread = null
    }

    override fun destroy() {
        Log.i(TAG, "destroy(), exiting process")
        stop()
        // Shizuku UserService processes are meant to be killed by Shizuku
        // itself when unbound, but exit explicitly too for a clean stop
        // when the app asks for it directly.
        kotlin.system.exitProcess(0)
    }

    companion object {
        private const val TAG = "HeadTrackerUserService"
    }
}
