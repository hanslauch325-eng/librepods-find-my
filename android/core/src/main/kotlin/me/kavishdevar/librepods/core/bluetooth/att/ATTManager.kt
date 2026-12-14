/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.core.bluetooth.att

import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.core.devices.Device

enum class ATTHandle(val value: Int) {
    TRANSPARENCY(0x18),
    LOUD_SOUND_REDUCTION(0x1B),
    HEARING_AID(0x2A)
}

/**
 * AirPods expose these settings on the classic ATT L2CAP channel (PSM 31).
 *
 * Keep each request on a short-lived socket. A persistent ATT connection can make
 * some AirPods disconnect, so reads and writes deliberately connect, transact,
 * validate the ATT response, and close the channel.
 *
 * Auf einigen Telefonen ist der Kanal gar nicht aufbaubar (Fluoride meldet
 * `Rcvd conn req for unknown PSM: 31`). Der Socket blockiert dann bis zum Timeout,
 * und die AirPods trennen daraufhin die **komplette** ACL-Verbindung – A2DP und HFP
 * inklusive. Deshalb gibt der Manager nach wenigen Fehlschlägen auf, bis das Gerät
 * neu verbunden wird: offene ATT-Versuche kosten sonst im Sekundentakt die Verbindung.
 */
class ATTManager(
    private val device: Device<*, *, *>
) {
    private val macParts = device.macAddress.value.split(":")
    private val tag = "ATTManager[${macParts[0]}:${macParts[1]}:${macParts[2]}]"
    private val transactionMutex = Mutex()

    /** Fehlgeschlagene Kanalaufbauten seit dem letzten Verbindungsaufbau. */
    @Volatile
    private var consecutiveFailures = 0

    /**
     * `true`, sobald der ATT-Kanal auf dieser Verbindung als unbrauchbar gilt.
     * Weitere Requests werden dann sofort verworfen, statt erneut einen Socket zu
     * öffnen und die ACL-Verbindung zu riskieren.
     */
    @Volatile
    private var giveUpUntilReconnect = false

    /** `true`, solange keine ATT-Requests mehr versucht werden. */
    val isSuspended: Boolean get() = giveUpUntilReconnect

    /**
     * `true`, sobald in diesem Prozess **einmal** eine ATT-Transaktion geklappt hat.
     *
     * Nur dann lohnt es sich, gespeicherte Einstellungen (Loud Sound Reduction,
     * Transparency) nach einem Verbindungsaufbau automatisch erneut zu senden. Auf Geräten,
     * auf denen der Kanal nicht aufbaubar ist, würde jeder solche Versuch die ACL-Verbindung
     * kosten – dort bleibt es bei „nur wenn der Nutzer etwas ändert“.
     */
    @Volatile
    var hasEverSucceeded = false
        private set

    /** Muss bei jedem neuen AACP-Verbindungsaufbau aufgerufen werden. */
    fun resetForReconnect() {
        consecutiveFailures = 0
        giveUpUntilReconnect = false
    }

    suspend fun readCharacteristic(handle: ATTHandle): ByteArray? = transact { socket ->
        val request = byteArrayOf(ATT_READ_REQUEST.toByte(), handle.value.toByte(), (handle.value shr 8).toByte())
        val response = exchange(socket, request)
        if (response.isEmpty()) {
            throw IllegalStateException("Empty ATT read response")
        }
        when (response[0].toInt() and 0xFF) {
            ATT_READ_RESPONSE -> response.copyOfRange(1, response.size)
            ATT_ERROR_RESPONSE -> throw attError("read", handle, response)
            else -> throw IllegalStateException(
                "Unexpected ATT read opcode 0x${response[0].toUByte().toString(16)}"
            )
        }
    }

    suspend fun writeCharacteristic(handle: ATTHandle, data: ByteArray): Boolean {
        if (data.size > MAX_ATTRIBUTE_VALUE_LENGTH) {
            Log.e(tag, "ATT value too large for ${handle.name}: ${data.size} bytes")
            return false
        }

        return try {
            transact { socket ->
                val request = byteArrayOf(
                    ATT_WRITE_REQUEST.toByte(),
                    handle.value.toByte(),
                    (handle.value shr 8).toByte()
                ) + data
                val response = exchange(socket, request)
                when {
                    response.size == 1 &&
                        (response[0].toUByte().toInt() and 0xFF) == ATT_WRITE_RESPONSE -> true
                    response.firstOrNull()?.toUByte()?.toInt() == ATT_ERROR_RESPONSE ->
                        throw attError("write", handle, response)
                    else -> throw IllegalStateException(
                        "Unexpected ATT write response for ${handle.name}: ${response.toHexString()}"
                    )
                }
            } ?: false
        } catch (e: Exception) {
            Log.e(tag, "ATT write failed for ${handle.name}: ${e.message}", e)
            false
        }
    }

    private suspend fun <T> transact(block: (BluetoothSocket) -> T): T? =
        transactionMutex.withLock {
            if (giveUpUntilReconnect) {
                Log.w(tag, "ATT channel unusable on this device; request skipped")
                return@withLock null
            }
            withContext(Dispatchers.IO) {
                var socket: BluetoothSocket? = null
                try {
                    withTimeout(TRANSACTION_TIMEOUT_MS) {
                        socket = device.createSocket(ATT_UUID, ATT_PSM)
                        socket!!.connect()
                        val result = block(socket!!)
                        consecutiveFailures = 0
                        hasEverSucceeded = true
                        result
                    }
                } catch (e: Exception) {
                    consecutiveFailures++
                    Log.e(
                        tag,
                        "ATT transaction failed ($consecutiveFailures/$MAX_FAILURES_BEFORE_GIVING_UP): " +
                            "${e.message}",
                        e
                    )
                    if (consecutiveFailures >= MAX_FAILURES_BEFORE_GIVING_UP) {
                        giveUpUntilReconnect = true
                        Log.w(
                            tag,
                            "Giving up on the ATT channel until the next connection: " +
                                "failed channel setups tear down the ACL link"
                        )
                    }
                    null
                } finally {
                    try {
                        socket?.close()
                    } catch (closeError: Exception) {
                        Log.w(tag, "Failed to close ATT socket cleanly: ${closeError.message}")
                    }
                }
            }
        }

    private fun exchange(socket: BluetoothSocket, request: ByteArray): ByteArray {
        socket.outputStream.apply {
            write(request)
            flush()
        }

        val responseBuffer = ByteArray(MAX_ATT_PDU_LENGTH)
        val count = socket.inputStream.read(responseBuffer)
        if (count <= 0) {
            throw IllegalStateException("AirPods closed ATT channel without a response")
        }
        return responseBuffer.copyOf(count)
    }

    private fun attError(operation: String, handle: ATTHandle, response: ByteArray): IllegalStateException {
        if (response.size >= 5) {
            val requestOpcode = response[1].toUByte().toInt()
            val errorHandle = (response[2].toUByte().toInt()) or
                (response[3].toUByte().toInt() shl 8)
            val errorCode = response[4].toUByte().toInt()
            return IllegalStateException(
                "ATT $operation rejected for ${handle.name}: request=0x${requestOpcode.toString(16)}, " +
                    "handle=0x${errorHandle.toString(16)}, error=0x${errorCode.toString(16)}"
            )
        }
        return IllegalStateException("Malformed ATT error response: ${response.toHexString()}")
    }

    private fun ByteArray.toHexString(): String =
        joinToString(" ") { "%02X".format(it.toUByte().toInt()) }

    private companion object {
        const val ATT_PSM = 31
        const val ATT_READ_REQUEST = 0x0A
        const val ATT_READ_RESPONSE = 0x0B
        const val ATT_WRITE_REQUEST = 0x12
        const val ATT_WRITE_RESPONSE = 0x13
        const val ATT_ERROR_RESPONSE = 0x01
        const val MAX_ATTRIBUTE_VALUE_LENGTH = 512
        const val MAX_ATT_PDU_LENGTH = 517

        /** Kurz halten: ein hängender Kanalaufbau kostet sonst die ganze Verbindung. */
        const val TRANSACTION_TIMEOUT_MS = 4_000L

        /** Nach so vielen Fehlschlägen wird der Kanal bis zum Neuverbinden aufgegeben. */
        const val MAX_FAILURES_BEFORE_GIVING_UP = 2

        val ATT_UUID: ParcelUuid = ParcelUuid.fromString("00000000-0000-0000-0000-000000000000")
    }
}
