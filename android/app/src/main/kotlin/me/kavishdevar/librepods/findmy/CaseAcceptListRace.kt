/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.findmy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.utils.OwnerConfigStore
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mirrors iOS `searchpartyd`'s hardware Filter Accept List Case connection strategy
 * (observed in iPhone HCI captures: `HCI_LE_Add_Device_To_Filter_Accept_List` for multiple
 * candidate Random Static Case MACs + `HCI_LE_Extended_Create_Connection` with
 * `Initiator_Filter_Policy = 1`).
 *
 * On Android, opening `connectGatt(ctx, autoConnect = true, cb, TRANSPORT_LE)` simultaneously
 * on up to 5 candidate Random Static Case MACs programs the Bluetooth controller's hardware
 * Filter Accept List directly in silicon. Even in heavily congested BLE environments (where
 * host `BluetoothLeScanner` callbacks or Qualcomm APCF filters drop packets) or background
 * scan throttling, the controller connects immediately on the first Case advertisement and
 * hands off the already-connected `BluetoothGatt` before encryption begins.
 */
internal object CaseAcceptListRace {
    private const val MAX_CANDIDATES = 5

    @Volatile
    private var hiddenApiUnlocked = false

    class SwappableGattCallback(
        private val onEarlyConnectionState: (BluetoothGatt, Int, Int) -> Unit
    ) : BluetoothGattCallback() {
        @Volatile
        var delegate: BluetoothGattCallback? = null

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val d = delegate
            if (d != null) {
                d.onConnectionStateChange(gatt, status, newState)
            } else {
                onEarlyConnectionState(gatt, status, newState)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            delegate?.onServicesDiscovered(gatt, status)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            delegate?.onDescriptorWrite(gatt, descriptor, status)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            delegate?.onCharacteristicWrite(gatt, characteristic, status)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            delegate?.onCharacteristicRead(gatt, characteristic, status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            delegate?.onCharacteristicRead(gatt, characteristic, value, status)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            delegate?.onCharacteristicChanged(gatt, characteristic)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            delegate?.onCharacteristicChanged(gatt, characteristic, value)
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            delegate?.onReadRemoteRssi(gatt, rssi, status)
        }
    }

    data class Win(
        val macUpper: String,
        val device: BluetoothDevice,
        val gatt: BluetoothGatt,
        val callback: SwappableGattCallback
    )

    @SuppressLint("MissingPermission")
    suspend fun connectFirst(
        context: Context,
        adapter: BluetoothAdapter,
        candidateMacs: List<String>,
        timeoutMs: Long,
        onLog: (String) -> Unit = {}
    ): Win? {
        val uniqueMacs = candidateMacs
            .map { it.uppercase(Locale.US) }
            .filter { it.length == 17 && it != "00:00:00:00:00:00" }
            .distinct()
            .take(MAX_CANDIDATES)
        if (uniqueMacs.isEmpty()) return null

        val appCtx = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        val resultDeferred = CompletableDeferred<Win?>()
        val opened = mutableListOf<BluetoothGatt>()
        var winnerGatt: BluetoothGatt? = null

        fun closeAllExcept(keep: BluetoothGatt?) {
            val snapshot = synchronized(opened) { opened.toList() }
            for (g in snapshot) {
                if (g === keep) continue
                runCatching { g.disconnect() }
                runCatching { g.close() }
            }
        }

        onLog("Filter Accept List hardware race (${uniqueMacs.size} MACs): ${uniqueMacs.joinToString()}")
        try {
            for (mac in uniqueMacs) {
                if (done.get()) break
                val dev = remoteRandomLeDevice(adapter, mac) ?: continue
                lateinit var cb: SwappableGattCallback
                cb = SwappableGattCallback { gatt, status, newState ->
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        if (done.compareAndSet(false, true)) {
                            winnerGatt = gatt
                            OwnerConfigStore.markRandomMacVerified(mac)
                            onLog("Filter Accept List hardware connect WON: $mac")
                            mainHandler.post { closeAllExcept(gatt) }
                            resultDeferred.complete(Win(mac, dev, gatt, cb))
                        } else {
                            // Another candidate already won; drop this late connection immediately.
                            runCatching { gatt.disconnect() }
                            runCatching { gatt.close() }
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED && done.get() && gatt !== winnerGatt) {
                        runCatching { gatt.close() }
                    }
                }
                val gatt = runCatching {
                    dev.connectGatt(appCtx, /* autoConnect = */ true, cb, BluetoothDevice.TRANSPORT_LE)
                }.getOrNull()
                if (gatt != null) {
                    synchronized(opened) { opened += gatt }
                }
            }

            if (synchronized(opened) { opened.isEmpty() }) return null
            return withTimeoutOrNull(timeoutMs) { resultDeferred.await() }
        } finally {
            done.set(true)
            closeAllExcept(winnerGatt)
        }
    }

    @SuppressLint("DiscouragedPrivateApi")
    fun remoteRandomLeDevice(adapter: BluetoothAdapter, macUpper: String): BluetoothDevice? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !hiddenApiUnlocked) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("Landroid/bluetooth/") }
            hiddenApiUnlocked = true
        }
        return runCatching {
            val m = BluetoothAdapter::class.java.getMethod(
                "getRemoteLeDevice",
                String::class.java,
                Int::class.javaPrimitiveType
            )
            m.invoke(adapter, macUpper, 1 /* ADDRESS_TYPE_RANDOM */) as? BluetoothDevice
        }.getOrNull() ?: runCatching { adapter.getRemoteDevice(macUpper) }.getOrNull()
    }
}
