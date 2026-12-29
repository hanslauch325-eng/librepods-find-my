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

    @Volatile
    private var cachedIBluetooth: Any? = null

    private fun wrapIfBinder(obj: Any?): Any? {
        if (obj == null) return null
        if (obj is android.os.IBinder) {
            return runCatching {
                val stub = Class.forName("android.bluetooth.IBluetooth\$Stub")
                stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, obj)
            }.getOrNull()
        }
        return obj
    }

    private fun createBluetoothDevice(macAddress: String): android.bluetooth.BluetoothDevice {
        val normalized = macAddress.trim().uppercase()
        val parcel = android.os.Parcel.obtain()
        return try {
            parcel.writeString(normalized)
            parcel.setDataPosition(0)
            android.bluetooth.BluetoothDevice.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun resolveIBluetoothDirect(): Any? {
        cachedIBluetooth?.let { existing ->
            val binder = runCatching { (existing as? android.os.IInterface)?.asBinder() }.getOrNull()
            if (binder == null || binder.isBinderAlive) return existing
            cachedIBluetooth = null
        }

        val serviceManagerClass = Class.forName("android.os.ServiceManager")
        val getServiceMethod = serviceManagerClass.getMethod("getService", String::class.java)

        // 1. bluetooth_manager -> IBluetoothManager -> getAdapter() / getBluetooth() / registerAdapter(null)
        val mgrBinder = runCatching { getServiceMethod.invoke(null, "bluetooth_manager") as? android.os.IBinder }.getOrNull()
        if (mgrBinder != null) {
            val mgrStub = runCatching { Class.forName("android.bluetooth.IBluetoothManager\$Stub") }.getOrNull()
            val mgr = runCatching {
                mgrStub?.getMethod("asInterface", android.os.IBinder::class.java)?.invoke(null, mgrBinder)
            }.getOrNull()
            if (mgr != null) {
                for (name in listOf("getAdapter", "getBluetooth")) {
                    val res = runCatching {
                        val m = mgr.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }
                        wrapIfBinder(m?.invoke(mgr))
                    }.getOrNull()
                    if (res != null) {
                        Log.i(TAG, "resolveIBluetoothDirect via IBluetoothManager.$name -> ${res.javaClass.name}")
                        cachedIBluetooth = res
                        return res
                    }
                }
                val fromRegister = runCatching {
                    val m = mgr.javaClass.methods.firstOrNull { it.name == "registerAdapter" && it.parameterCount == 1 }
                    if (m != null) {
                        val cbIface = m.parameterTypes[0]
                        val dummyBinder = android.os.Binder()
                        val cbProxy = java.lang.reflect.Proxy.newProxyInstance(
                            cbIface.classLoader,
                            arrayOf(cbIface)
                        ) { _, method, _ ->
                            when (method.name) {
                                "asBinder" -> dummyBinder
                                "toString" -> "LibrePodsBtMgrCb"
                                "hashCode" -> System.identityHashCode(dummyBinder)
                                "equals" -> false
                                else -> null
                            }
                        }
                        val out = wrapIfBinder(m.invoke(mgr, cbProxy))
                        runCatching {
                            mgr.javaClass.methods.firstOrNull { it.name == "unregisterAdapter" && it.parameterCount == 1 }
                                ?.invoke(mgr, cbProxy)
                        }
                        out
                    } else null
                }.onFailure { Log.w(TAG, "registerAdapter(cbProxy) failed", it) }.getOrNull()
                if (fromRegister != null) {
                    Log.i(TAG, "resolveIBluetoothDirect via IBluetoothManager.registerAdapter -> ${fromRegister.javaClass.name}")
                    cachedIBluetooth = fromRegister
                    return fromRegister
                }
                Log.w(
                    TAG,
                    "IBluetoothManager methods: " + mgr.javaClass.methods.map { "${it.name}(${it.parameterCount})" }.distinct().sorted().joinToString(",")
                )
            }
        }

        // 2. Legacy direct "bluetooth" binder
        val rawBinder = runCatching { getServiceMethod.invoke(null, "bluetooth") as? android.os.IBinder }.getOrNull()
        val legacy = wrapIfBinder(rawBinder)
        if (legacy != null) {
            cachedIBluetooth = legacy
            return legacy
        }
        return null
    }

    override fun setBluetoothMetadata(macAddress: String, key: Int, value: ByteArray): Boolean {
        return try {
            val device = createBluetoothDevice(macAddress)
            val iBluetooth = resolveIBluetoothDirect() ?: run {
                Log.w(TAG, "setBluetoothMetadata: could not resolve IBluetooth binder")
                return false
            }

            val m5 = iBluetooth.javaClass.methods.firstOrNull {
                it.name == "setMetadata" && it.parameterCount == 5 &&
                    it.parameterTypes[0] == android.bluetooth.BluetoothDevice::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == ByteArray::class.java &&
                    it.parameterTypes[3].isInstance(shellAttributionSource) &&
                    it.parameterTypes[4].methods.any { method ->
                        method.name == "awaitResultNoInterrupt" &&
                            method.parameterTypes.singleOrNull() == java.time.Duration::class.java
                    }
            }
            val m4 = iBluetooth.javaClass.methods.firstOrNull {
                it.name == "setMetadata" && it.parameterCount == 4 &&
                    it.parameterTypes[0] == android.bluetooth.BluetoothDevice::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == ByteArray::class.java
            }
            val res = if (m5 != null) {
                m5.isAccessible = true
                val recvCls = m5.parameterTypes[4]
                val recv = runCatching { recvCls.getMethod("get").invoke(null) }.getOrNull()
                    ?: recvCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                m5.invoke(iBluetooth, device, key, value, shellAttributionSource, recv)
                val awaitResult = recv.javaClass.methods.firstOrNull {
                    it.name == "awaitResultNoInterrupt" && it.parameterTypes.singleOrNull() == java.time.Duration::class.java
                }?.invoke(recv, java.time.Duration.ofSeconds(3))
                val valueObj = awaitResult?.javaClass?.methods?.firstOrNull {
                    it.name == "getValue" && it.parameterCount == 1
                }?.invoke(awaitResult, java.lang.Boolean.FALSE)
                valueObj == true
            } else if (m4 != null) {
                m4.isAccessible = true
                m4.invoke(iBluetooth, device, key, value, shellAttributionSource) as? Boolean ?: false
            } else {
                val m3 = iBluetooth.javaClass.methods.firstOrNull {
                    it.name == "setMetadata" && it.parameterCount == 3 &&
                        it.parameterTypes[0] == android.bluetooth.BluetoothDevice::class.java &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[2] == ByteArray::class.java
                }
                if (m3 != null) {
                    m3.isAccessible = true
                    m3.invoke(iBluetooth, device, key, value) as? Boolean ?: false
                } else {
                    val metaMethods = iBluetooth.javaClass.methods.filter { it.name.contains("Metadata", ignoreCase = true) }
                    Log.w(TAG, "No matching setMetadata on ${iBluetooth.javaClass.name}; candidates=${metaMethods.map { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})" }}")
                    false
                }
            }
            Log.i(TAG, "setBluetoothMetadata key=$key mac=$macAddress val=${value.decodeToString()} -> $res")
            res
        } catch (t: Throwable) {
            Log.e(TAG, "Error in setBluetoothMetadata key=$key", t)
            false
        }
    }

    override fun getBluetoothMetadata(macAddress: String, key: Int): ByteArray? {
        return try {
            val device = createBluetoothDevice(macAddress)
            val iBluetooth = resolveIBluetoothDirect() ?: return null
            val m4 = iBluetooth.javaClass.methods.firstOrNull {
                it.name == "getMetadata" && it.parameterCount == 4 &&
                    it.parameterTypes[0] == android.bluetooth.BluetoothDevice::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            if (m4 != null) {
                m4.isAccessible = true
                val recvCls = m4.parameterTypes[3]
                val recv = runCatching { recvCls.getMethod("get").invoke(null) }.getOrNull()
                    ?: recvCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                m4.invoke(iBluetooth, device, key, shellAttributionSource, recv)
                val awaitResult = recv.javaClass.methods.firstOrNull {
                    it.name == "awaitResultNoInterrupt" && it.parameterTypes.singleOrNull() == java.time.Duration::class.java
                }?.invoke(recv, java.time.Duration.ofSeconds(3))
                return awaitResult?.javaClass?.methods?.firstOrNull {
                    it.name == "getValue" && it.parameterCount == 1
                }?.invoke(awaitResult, null) as? ByteArray
            }
            val m3 = iBluetooth.javaClass.methods.firstOrNull {
                it.name == "getMetadata" && it.parameterCount == 3 &&
                    it.parameterTypes[0] == android.bluetooth.BluetoothDevice::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            if (m3 != null) {
                m3.isAccessible = true
                return m3.invoke(iBluetooth, device, key, shellAttributionSource) as? ByteArray
            }
            null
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
            if (profile !in setOf(android.bluetooth.BluetoothProfile.A2DP, android.bluetooth.BluetoothProfile.HEADSET) ||
                policy !in setOf(0, 100) || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false
            val result = java.util.concurrent.CompletableFuture<Boolean>()
            val accepted = adapter.getProfileProxy(systemContext, object : android.bluetooth.BluetoothProfile.ServiceListener {
                override fun onServiceConnected(p: Int, proxy: android.bluetooth.BluetoothProfile) {
                    try {
                        if (result.isDone || p != profile) return
                        val type = android.bluetooth.BluetoothDevice::class.java
                        val applied = proxy.javaClass.getMethod("setConnectionPolicy", type, Int::class.javaPrimitiveType)
                            .invoke(proxy, device, policy) == true
                        val connected = applied && (policy == 0 ||
                            proxy.getConnectionState(device) == android.bluetooth.BluetoothProfile.STATE_CONNECTED ||
                            proxy.javaClass.getMethod("connect", type).invoke(proxy, device) == true)
                        result.complete(connected)
                    } catch (e: Exception) {
                        Log.w(TAG, "Profile operation failed", e)
                    } finally {
                        result.complete(false)
                        adapter.closeProfileProxy(p, proxy)
                    }
                }
                override fun onServiceDisconnected(p: Int) { result.complete(false) }
            }, profile)
            if (!accepted) return false
            try {
                result.get(4, java.util.concurrent.TimeUnit.SECONDS)
            } finally {
                result.cancel(false)
            }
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
