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
import android.util.Log

/**
 * Ermittelt die lokale Bluetooth-Adresse des Telefons.
 *
 * Wird für den AACP-Opcode `0x0014` ([AACPManager.sendConnectPriorityList]) gebraucht:
 * das iPhone schickt dort seine eigenen Adressen an die AirPods. Auszug aus dem
 * HCI-Capture (`bluetoothd-hci-latest.pklg`, t = 150,225 s, mitten im Find-My-Fenster):
 *
 * ```text
 * 04 00 04 00  14 00  02  A1 83 7E A4 4E FC  CC AA A3 AE C0 30
 *                     cnt  └─ Adresse 1 ───┘└─ Adresse 2 ───┘
 * ```
 *
 * Die Adressbytes stehen — wie bei allen AACP-Paketen — little-endian. Rückwärts gelesen
 * ergeben sich `FC:4E:A4:7E:83:A1` und `30:C0:AE:A3:AA:CC`; die zweite Adresse taucht im
 * selben Capture als eigenes LE-Gerät auf, was die Byte-Reihenfolge bestätigt.
 */
object LocalBluetoothAddress {

    private const val TAG = "LocalBtAddress"

    /** Sentinel, den Android zurückgibt, wenn die Adresse nicht herausgegeben wird. */
    private const val UNAVAILABLE = "02:00:00:00:00:00"

    /**
     * `android.permission.LOCAL_MAC_ADDRESS` ist @SystemApi und daher nicht als Konstante
     * in [Manifest.permission] vorhanden — im Manifest wird sie als Literal deklariert.
     */
    private const val PERMISSION_LOCAL_MAC_ADDRESS = "android.permission.LOCAL_MAC_ADDRESS"

    private val MAC_REGEX = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

    @Volatile
    private var cached: String? = null

    /**
     * Liefert die lokale Bluetooth-Adresse im Format `AA:BB:CC:DD:EE:FF` oder `null`.
     *
     * Reihenfolge:
     * 1. `BluetoothAdapter.getAddress()` — funktioniert nur mit `LOCAL_MAC_ADDRESS`
     *    (steht im Manifest; auf den meisten Geräten nicht erteilt).
     * 2. Root-Fallback über `settings get secure bluetooth_address`. Wird nur ausgeführt,
     *    wenn wir **nicht** im Main-Thread sind (`waitFor()` blockiert).
     */
    fun get(context: Context): String? {
        cached?.let { return it }

        // 1) Offizielle API
        try {
            if (context.checkSelfPermission(PERMISSION_LOCAL_MAC_ADDRESS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                val address = context.getSystemService(BluetoothManager::class.java)?.adapter?.address
                if (!address.isNullOrBlank() && address != UNAVAILABLE && MAC_REGEX.matches(address)) {
                    Log.i(TAG, "Lokale BT-Adresse über LOCAL_MAC_ADDRESS: $address")
                    cached = address
                    return address
                }
            } else {
                Log.d(TAG, "LOCAL_MAC_ADDRESS nicht erteilt")
            }
        } catch (e: Exception) {
            Log.w(TAG, "getAddress() fehlgeschlagen: ${e.message}")
        }

        // 2) Root-Fallback (nie im Main-Thread, waitFor() blockiert)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.d(TAG, "su-Fallback übersprungen (Main-Thread)")
            return null
        }
        try {
            val process = Runtime.getRuntime()
                .exec(arrayOf("su", "-c", "settings get secure bluetooth_address"))
            val exit = process.waitFor()
            if (exit == 0) {
                val address = process.inputStream.bufferedReader().use { it.readLine() }?.trim()
                if (!address.isNullOrBlank() && MAC_REGEX.matches(address)) {
                    Log.i(TAG, "Lokale BT-Adresse über su: $address")
                    cached = address
                    return address
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "su-Fallback fehlgeschlagen: ${e.message}")
        }

        Log.w(TAG, "Lokale BT-Adresse nicht ermittelbar")
        return null
    }
}
