/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors
    GPL-3.0-or-later
*/

package me.kavishdevar.librepods.services

import android.bluetooth.BluetoothAdapter
import android.bluetooth.IBluetooth
import android.content.AttributionSource
import android.content.pm.PackageManager
import android.os.IInterface
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper

object BluetoothMetadataManager {
    private const val TAG = "BluetoothMetadataManager"
    private val adapter: BluetoothAdapter? by lazy { BluetoothAdapter.getDefaultAdapter() }

    @Volatile
    private var privilegedService: IBluetooth? = null
    @Volatile
    private var attributionSource: AttributionSource? = null

    @Synchronized
    fun initialize(): Boolean {
        if (privilegedService != null && attributionSource != null) return true

        Log.d(TAG, "Initializing BluetoothMetadataManager via Shizuku...")

        val currentAdapter = adapter ?: return false
        if (!currentAdapter.isEnabled) {
            Log.w(TAG, "BluetoothAdapter is disabled.")
            return false
        }

        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Shizuku permission is not granted.")
            return false
        }

        return try {
            // 1. Bypass Hidden API
            HiddenApiBypass.addHiddenApiExemptions("")

            // 2. Steal mService (The Bluetooth Binder)
            val mServiceField = BluetoothAdapter::class.java.getDeclaredField("mService")
            mServiceField.isAccessible = true
            var serviceObj = mServiceField.get(currentAdapter) ?: throw RuntimeException("mService is null")

            if (serviceObj.javaClass.name.contains("IBluetoothManager")) {
                try {
                    val getBluetoothMethod = serviceObj.javaClass.getMethod("getBluetooth")
                    val subObj = getBluetoothMethod.invoke(serviceObj)
                    if (subObj != null) serviceObj = subObj
                } catch (_: Exception) {
                    try {
                        val getAdapterServiceMethod = serviceObj.javaClass.getMethod("getAdapterService")
                        val subObj = getAdapterServiceMethod.invoke(serviceObj)
                        if (subObj != null) serviceObj = subObj
                    } catch (_: Exception) {}
                }
            }

            val rawBinder = (serviceObj as IInterface).asBinder()
            val shizukuBinder = ShizukuBinderWrapper(rawBinder)
            privilegedService = IBluetooth.Stub.asInterface(shizukuBinder)

            // 3. CREATE SHELL ATTRIBUTION SOURCE (UID 2000, com.android.shell)
            val builderClass = Class.forName("android.content.AttributionSource\$Builder")
            val builderCtor = builderClass.getConstructor(Int::class.javaPrimitiveType)
            val builderInstance = builderCtor.newInstance(2000)

            val setPackageMethod = builderClass.getMethod("setPackageName", String::class.java)
            setPackageMethod.invoke(builderInstance, "com.android.shell")

            val buildMethod = builderClass.getMethod("build")
            val shellSource = buildMethod.invoke(builderInstance) as AttributionSource
            attributionSource = shellSource

            Log.i(TAG, "BluetoothMetadataManager initialization complete! (IBluetooth: $privilegedService)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize BluetoothMetadataManager", e)
            false
        }
    }

    fun setMetadata(macAddress: String, key: Int, value: ByteArray): Boolean {
        if (!initialize()) return false
        val currentAdapter = adapter ?: return false
        return try {
            val device = currentAdapter.getRemoteDevice(macAddress)
            val service = privilegedService ?: return false
            val source = attributionSource ?: return false
            val result = service.setMetadata(device, key, value, source)
            Log.i(TAG, "setMetadata key=$key mac=$macAddress -> $result")
            result
        } catch (e: Exception) {
            Log.e(TAG, "setMetadata failed for mac=$macAddress key=$key", e)
            false
        }
    }

    fun getMetadata(macAddress: String, key: Int): ByteArray? {
        if (!initialize()) return null
        val currentAdapter = adapter ?: return null
        return try {
            val device = currentAdapter.getRemoteDevice(macAddress)
            val service = privilegedService ?: return null
            val source = attributionSource ?: return null
            service.getMetadata(device, key, source)
        } catch (e: Exception) {
            Log.e(TAG, "getMetadata failed for mac=$macAddress key=$key", e)
            null
        }
    }
}
