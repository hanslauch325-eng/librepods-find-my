package me.kavishdevar.librepods.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.ParcelUuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.createBluetoothSocket
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial

/**
 * One-shot case-sound dispatcher.
 *
 * Classic Bluetooth is preferred when the known AirPods Classic ACL is connected. Otherwise
 * OwnerKeepAliveTester performs the dynamic rotating-address BLE setup and emits the same
 * 01 00 02 command on FD44/4f860002. No keys are handled or logged here.
 */
class CaseSoundController(
    private val context: Context,
    private val ownerTester: OwnerKeepAliveTester
) {
    companion object {
        const val CLASSIC_CASE_ADDRESS = "DC:E5:41:68:B6:E7"
        const val CLASSIC_PSM = 0x100D
        private val CLASSIC_UUID = ParcelUuid.fromString(
            "74ec2172-0bad-4d01-8f77-997b2be0722a"
        )
        private val SOUND_HEADER = byteArrayOf(0x01, 0x04, 0x02)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var classicSocket: BluetoothSocket? = null

    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    private val _status = MutableStateFlow("Aus")
    val status = _status.asStateFlow()

    @SuppressLint("MissingPermission")
    fun play(materials: List<BeaconKeyMaterial>, slot: OwnerKeepAliveTester.Slot) {
        if (_busy.value) return
        _busy.value = true
        _status.value = "Verbinde …"
        job?.cancel()
        job = scope.launch {
            try {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                val device = adapter?.getRemoteDevice(CLASSIC_CASE_ADDRESS)
                if (adapter != null && device != null && isConnected(device)) {
                    log("Transport: Classic L2CAP PSM 0x100D")
                    playClassic(adapter, device)
                } else {
                    log("Transport: BLE FD44 owner fallback")
                    _status.value = "BLE FD44 …"
                    ownerTester.setMaterials(materials)
                    ownerTester.startSoundOnly(slot)
                    delay(12_000L)
                }
            } catch (t: Throwable) {
                log("Fehler: " + t.javaClass.simpleName + ": " + (t.message ?: "unbekannt"))
            } finally {
                closeClassic()
                _busy.value = false
                if (!_status.value.startsWith("Fehler")) _status.value = "Aus"
            }
        }
    }

    fun close() {
        job?.cancel()
        job = null
        closeClassic()
        ownerTester.close()
        _busy.value = false
        _status.value = "Aus"
    }

    private suspend fun playClassic(
        adapter: android.bluetooth.BluetoothAdapter,
        device: BluetoothDevice
    ) {
        _status.value = "Classic 0x100D …"
        val socket = createBluetoothSocket(adapter, device, CLASSIC_UUID, CLASSIC_PSM)
        classicSocket = socket
        try {
            socket.connect()
            log("Classic connected; sending opcode 01 04 02")
            socket.outputStream.write(SOUND_HEADER)
            socket.outputStream.flush()

            val buffer = ByteArray(512)
            val deadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < deadline) {
                try {
                    val count = socket.inputStream.read(buffer)
                    if (count > 0) log("Classic response received: " + count + " B")
                    else break
                } catch (_: java.net.SocketTimeoutException) {
                    break
                }
            }
        } finally {
            closeClassic()
            log("Classic L2CAP closed")
        }
    }

    @SuppressLint("MissingPermission")
    private fun isConnected(device: BluetoothDevice): Boolean = runCatching {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
    }.getOrDefault(false)

    private fun closeClassic() {
        runCatching { classicSocket?.close() }
        classicSocket = null
    }

    private fun log(message: String) {
        _status.value = message
    }
}
