/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors
    GPL-3.0-or-later
*/

package me.kavishdevar.librepods.services

import android.content.Context
import android.util.Log
import me.kavishdevar.librepods.core.privileged.ShizukuHeadTracker

/**
 * Singleton holder providing clean access to privileged operations (Bluetooth metadata,
 * profile connection policy, and /dev/uhid head tracking) backed by Shizuku.
 */
object PrivilegedServiceHolder {
    private const val TAG = "PrivilegedServiceHolder"

    fun setBluetoothMetadata(context: Context, macAddress: String, key: Int, value: ByteArray): Boolean {
        val shizukuRes = try {
            ShizukuHeadTracker.setBluetoothMetadata(context, macAddress, key, value)
        } catch (t: Throwable) {
            false
        }
        if (shizukuRes) return true

        return try {
            BluetoothMetadataManager.setMetadata(macAddress, key, value)
        } catch (t: Throwable) {
            Log.e(TAG, "Error setting metadata via PrivilegedServiceHolder for mac=$macAddress key=$key", t)
            false
        }
    }

    fun getBluetoothMetadata(context: Context, macAddress: String, key: Int): ByteArray? {
        val shizukuRes = try {
            ShizukuHeadTracker.getBluetoothMetadata(context, macAddress, key)
        } catch (t: Throwable) {
            null
        }
        if (shizukuRes != null) return shizukuRes

        return try {
            BluetoothMetadataManager.getMetadata(macAddress, key)
        } catch (t: Throwable) {
            Log.e(TAG, "Error getting metadata via PrivilegedServiceHolder for mac=$macAddress key=$key", t)
            null
        }
    }

    fun setConnectionPolicy(context: Context, macAddress: String, profile: Int, policy: Int): Boolean {
        return try {
            ShizukuHeadTracker.setConnectionPolicy(context, macAddress, profile, policy)
        } catch (t: Throwable) {
            Log.e(TAG, "Error setting connection policy via PrivilegedServiceHolder for mac=$macAddress profile=$profile", t)
            false
        }
    }
}
