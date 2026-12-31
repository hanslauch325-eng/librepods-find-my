/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors
    GPL-3.0-or-later
*/

package me.kavishdevar.librepods.core.bluetooth.aacp

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.provider.Settings
import android.util.Log
import me.kavishdevar.librepods.core.privileged.PrivilegedShell

/**
 * Determines the phone's local Bluetooth address.
 *
 * Needed for AACP opcode `0x0014` ([AACPManager.sendConnectPriorityList]): the iPhone sends
 * its own addresses to the AirPods there. Excerpt from the HCI capture
 * (`bluetoothd-hci-latest.pklg`, t = 150.225 s, in the middle of the Find My window):
 *
 * ```text
 * 04 00 04 00  14 00  02  A1 83 7E A4 4E FC  CC AA A3 AE C0 30
 *                     cnt  └─ Address 1 ───┘└─ Address 2 ───┘
 * ```
 *
 * As in all AACP packets, the address bytes are little-endian. Read in reverse they yield
 * `FC:4E:A4:7E:83:A1` and `30:C0:AE:A3:AA:CC`; the second address appears in the same capture
 * as a local LE device, confirming the byte order.
 */
object LocalBluetoothAddress {

    private const val TAG = "LocalBtAddress"

    /** Sentinel value returned by Android when the address is withheld. */
    private const val UNAVAILABLE = "02:00:00:00:00:00"

    /**
     * `android.permission.LOCAL_MAC_ADDRESS` is `@SystemApi` and therefore not exposed as a
     * constant in [Manifest.permission] — it is declared as a literal in the manifest.
     */
    private const val PERMISSION_LOCAL_MAC_ADDRESS = "android.permission.LOCAL_MAC_ADDRESS"

    private val MAC_REGEX = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

    @Volatile
    private var cached: String? = null

    /**
     * Returns the local Bluetooth address formatted as `AA:BB:CC:DD:EE:FF`, or `null`.
     *
     * Lookup order:
     * 1. `BluetoothAdapter.getAddress()` — works only with `LOCAL_MAC_ADDRESS`
     *    (declared in the manifest; not granted on most devices).
     * 2. Direct `Settings.Secure` read (`bluetooth_address`).
     * 3. Privileged shell fallback via `settings get secure bluetooth_address`. Only executed
     *    off the main thread (`waitFor()` blocks).
     */
    fun get(context: Context): String? {
        cached?.let { return it }

        // 1) Official API
        try {
            if (context.checkSelfPermission(PERMISSION_LOCAL_MAC_ADDRESS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                val address = context.getSystemService(BluetoothManager::class.java)?.adapter?.address
                if (!address.isNullOrBlank() && address != UNAVAILABLE && MAC_REGEX.matches(address)) {
                    Log.i(TAG, "Local BT address via LOCAL_MAC_ADDRESS: $address")
                    cached = address
                    return address
                }
            } else {
                Log.d(TAG, "LOCAL_MAC_ADDRESS not granted")
            }
        } catch (e: Exception) {
            Log.w(TAG, "getAddress() failed: ${e.message}")
        }

        // 2) Direct Settings.Secure read (works e.g. with WRITE_SECURE_SETTINGS via Shizuku)
        try {
            val direct = Settings.Secure.getString(context.contentResolver, "bluetooth_address")?.trim()
            if (!direct.isNullOrBlank() && direct != UNAVAILABLE && MAC_REGEX.matches(direct)) {
                Log.i(TAG, "Local BT address via Settings.Secure: $direct")
                cached = direct
                return direct
            }
        } catch (_: Throwable) {
        }

        // 3) PrivilegedShell: Shizuku first, root (su) fallback only (never on main thread)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.d(TAG, "Shell fallback skipped (main thread)")
            return null
        }
        try {
            val res = PrivilegedShell.execArgs(
                arrayOf("settings", "get", "secure", "bluetooth_address"),
                timeoutMs = 3_000L
            )
            if (res.isSuccess) {
                val address = res.stdout.lineSequence().firstOrNull()?.trim()
                if (!address.isNullOrBlank() && address != UNAVAILABLE && MAC_REGEX.matches(address)) {
                    Log.i(TAG, "Local BT address via ${res.backend}: $address")
                    cached = address
                    return address
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Shell fallback failed: ${e.message}")
        }

        Log.w(TAG, "Could not determine local BT address")
        return null
    }
}
