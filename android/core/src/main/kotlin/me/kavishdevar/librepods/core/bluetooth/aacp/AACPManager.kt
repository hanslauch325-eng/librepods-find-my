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

package me.kavishdevar.librepods.core.bluetooth.aacp

import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacketType
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AudioSourcePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.BatteryInfoPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.BudRolePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ConnectedDevicesPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ControlCommandPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.CustomEqPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.EarDetectionResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.InformationPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.MagicKeyResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RTBuddyPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RenamePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.StemPressPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.Capability
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CapabilityEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ConnectOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.RTBuddyDescriptor
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SensorDataWxBuddyPayload
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.privileged.HeadFrame
import me.kavishdevar.librepods.core.privileged.HeadPoseSample
import me.kavishdevar.librepods.core.privileged.HeadPoseTelemetry
import me.kavishdevar.librepods.core.privileged.ShizukuHeadTracker
import me.kavishdevar.librepods.core.privileged.TempestConstants
import me.kavishdevar.librepods.core.privileged.TempestRecenter
import me.kavishdevar.librepods.core.utils.HeadTracking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class AACPManager(private val device: AppleDevice) {
    private val macParts = device.macAddress.value.split(":")
    private val TAG = "AACPManager[${macParts[0]}:${macParts[1]}:${macParts[2]}]"

    private var socket: BluetoothSocket? = null
    private val micLock = Any()
    private var micGeneration = 0L
    private val micPackets = java.util.concurrent.atomic.AtomicLong()

    /** Sammelt die `0x0027`-Fragmente je Komponentenname (z. B. `H3VHPY00RSP0000UHZ`). */
    private val certificateFragments = ConcurrentHashMap<String, ByteArrayOutputStream>()

    /** Nonce des letzten GAPA-Challenge; nötig, um die Antwort der AirPods zu prüfen. */
    @Volatile
    private var gapaNonce: ByteArray? = null

    /** Ergebnis der letzten GAPA-Prüfung, menschenlesbar. */
    @Volatile
    var gapaVerification: String? = null
        private set

    /** Empfangene DER-Zertifikate je Komponentenname. */
    @Volatile
    var gapaCertificates: Map<String, ByteArray> = emptyMap()
        private set

    /** Listener für eingehende UARP-Nachrichten (AACP Opcode 0x4F, rein lesend für Firmware-Check). */
    private val uarpListeners = java.util.concurrent.CopyOnWriteArraySet<(ByteArray) -> Unit>()

    fun addUarpListener(listener: (ByteArray) -> Unit) {
        uarpListeners.add(listener)
    }

    fun removeUarpListener(listener: (ByteArray) -> Unit) {
        uarpListeners.remove(listener)
    }

    /**
     * Sendet eine einzelne UARP-L3-Nachricht über AACP Opcode `0x4F` (`UARP_DATA`):
     * `04 00 04 00 4F 00 [len u16 LE] [uarpMessage]`.
     */
    fun sendUarpMessage(uarpMessage: ByteArray): Boolean {
        val len = uarpMessage.size
        val frame = ByteArray(8 + len)
        frame[0] = 0x04
        frame[1] = 0x00
        frame[2] = 0x04
        frame[3] = 0x00
        frame[4] = MessageOpcode.UARP_DATA.value
        frame[5] = 0x00
        frame[6] = (len and 0xFF).toByte()
        frame[7] = ((len ushr 8) and 0xFF).toByte()
        System.arraycopy(uarpMessage, 0, frame, 8, len)
        return sendRawPacket(frame)
    }

    private val rtBuddyManager = RTBuddyManager(::sendPacket)

    private suspend fun sendDelayedInitPackets() {
        socket?.let {
            while (!it.isConnected) {
                Log.i(TAG, "waiting for connection...")
                delay(500.milliseconds)
            }
            Log.i(TAG, "initializing connection")

            connectService4()
            delay(200.milliseconds)
            sendSourceFeatureCapabilities()
            delay(200.milliseconds)
            sendNotificationRequest()
            delay(200.milliseconds)
            sendCountryCode()
            delay(200.milliseconds)
            sendRequestMagicKeys((MagicKeyType.IRK.value + MagicKeyType.ENC_KEY.value).toByte())
            // CONNECT_PRIORITY_LIST wird einmal explizit am gemessenen Punkt des Find-My-Flows
            // gesendet; sie gehört nicht in eine wiederholte allgemeine Socket-Initialisierung.
        } ?: run {
            Log.e(TAG, "socket is null after creation")
        }
    }

    fun connect(): Boolean {
        if (socket != null && socket!!.isConnected) {
            Log.i(TAG, "Already connected")
            return true
        }
        try {
            socket = device.createSocket(ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a"),  4097)
        } catch (e: Exception) {
            Log.e(TAG, "failed to create socket", e)
            return false
        }

        socket?.let { socket ->
            try {
                Log.i(TAG, "connecting...")
                socket.connect()
            } catch (e: Exception) {
                Log.e(TAG, "failed to connect", e)
                return false
            }

            if (socket.isConnected) {
                Log.i(TAG, "connected!")
            }

            CoroutineScope(Dispatchers.IO).launch {
                sendDelayedInitPackets()
            }

            CoroutineScope(Dispatchers.IO).launch {
                Log.i(TAG, "starting to read data...")

                while (socket.isConnected) {
                    try {
                        val buffer = ByteArray(1024)
                        val bytesRead = socket.inputStream.read(buffer)
                        var data: ByteArray
                        if (bytesRead > 0) {
                            data = buffer.copyOfRange(0, bytesRead)
                            try {
                                processPacket(data)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error processing received packet: ${e.message}")
                                e.printStackTrace()
                            }

                        } else if (bytesRead == -1) {
                            Log.i("AirPodsService", "socket closed (bytesRead = -1)")
                        }
                    } catch (e: Exception) {
                        Log.i(TAG, "Error reading data, we have probably disconnected.")
                        e.printStackTrace()
                    }
                }
            }
        } ?: run {
            Log.e(TAG, "socket is null after creation")
        }
        return true
    }

    fun sendRawPacket(data: ByteArray): Boolean {
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.fromByte(data[4]),
            payload = data.copyOfRange(6, data.size),
            type = AACPPacketType.fromByte(data[0]),
            service = data[2]
        )
        return sendPacket(packet)
    }

    fun sendPacket(packet: AACPPacket): Boolean {
        try {
            Log.d(TAG, "Sending packet: ${packet.rawPacket.size} B, opcode=${packet.type}")

            val socket = this.socket ?: run {
                Log.e(TAG, "Can't send packet: Socket is null")
                return false
            }

            if (socket.isConnected) {
                socket.outputStream?.write(packet.rawPacket)
                socket.outputStream?.flush()

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }

                return true
            } else {
                Log.d(TAG, "Can't send packet: Socket not initialized or connected")
                return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending packet: ${e.message}")
            return false
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun processPacket(packet: ByteArray) {
        if (!packet.toHexString().startsWith("04000400")) {
            Log.w(
                TAG, "Received packet does not start with expected header: ${
                    packet.joinToString(" ") {
                        "%02X".format(it)
                    }
                }")
            return
        }
        if (packet.size < 6) {
            Log.w(
                TAG, "Received packet too short: ${packet.joinToString(" ") { "%02X".format(it) }}"
            )
            return
        }
//        Log.d(TAG, "received packet: ${packet.toHexString()}")
        val opcode = packet[4]
        when (MessageOpcode.fromByte(opcode)) {
            MessageOpcode.BUD_ROLE -> {
                val packet = BudRolePacket.parse(packet)

                device.updateState {
                    it.copy(
                        primaryComponent = packet.primary,
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }
            MessageOpcode.CAPABILITIES -> {
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CAPABILITIES,
                    payload = payload
                )

                device.updateState {
                    it.copy(
                        capabilities = parseCapabilitiesResponse(packet.rawPacket),
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.BATTERY_INFO -> {
                val batteryPacket = BatteryInfoPacket.parse(packet)
                val cacheDisconnectedComponentBattery =
                    device.settings.value.cacheDisconnectedComponentBattery

                device.updateState { state ->
                    val previous = state.battery.associateBy { it.component }

                    val updates = batteryPacket.batteries.associate { battery ->
                        val existing = previous[battery.component]

                        battery.component to if (
                            cacheDisconnectedComponentBattery &&
                            battery.status == BatteryStatus.DISCONNECTED &&
                            existing != null &&
                            battery.source == BatterySource.AACP
                        ) {
                            battery.copy(level = existing.level)
                        } else {
                            battery
                        }
                    }

                    val merged = if (cacheDisconnectedComponentBattery) {
                        (state.battery.filterNot { it.component in updates } + updates.values).toSet()
                    } else {
                        updates.values.toSet()
                    }

                    state.copy(
                        battery = merged,
                        aacpPackets = state.aacpPackets + batteryPacket
                    )
                }
            }

            MessageOpcode.CONTROL_COMMAND -> {
                val controlCommandPacket = ControlCommandPacket.parse(packet)
                val controlCommand = controlCommandPacket.controlCommand

                Log.i(TAG, "Received control command: ${controlCommand.identifier}, value: ${controlCommand.value.toHexString()}")

                device.updateState {
                    it.copy(
                        controlStates = it.controlStates.toMutableMap().apply {
                            put(controlCommand.identifier, controlCommand.value)
                        }
                    )
                }

                if (controlCommand.identifier == ControlCommandIdentifier.OWNS_CONNECTION) {
                    val owns = controlCommand.value[0] == 0x01.toByte()
                    device.updateState {
                        it.copy(
                            owns = owns
                        )
                    }
                    Log.i(TAG, "Owns connection: $owns")
                }

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + controlCommandPacket
                    )
                }
            }

            MessageOpcode.EAR_DETECTION -> {
                val earDetectionResponsePacket = EarDetectionResponsePacket.parse(packet, device.state.value.primaryComponent == DeviceComponent.LEFT)

                device.updateState {
                    it.copy(
                        componentState = earDetectionResponsePacket.componentStates,
                        aacpPackets = it.aacpPackets + earDetectionResponsePacket
                    )
                }
            }

            MessageOpcode.CONVERSATION_AWARENESS -> {
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CONVERSATION_AWARENESS,
                    payload = packet.copyOfRange(6, packet.size)
                )
                device.updateState {
                    it.copy(
                        conversationAwarenessState = payload.getOrElse(3, {0}).toInt(),
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.BUDDY_COMMAND -> {
                val packet = RTBuddyPacket.parse(packet)

                val rtBuddyPayload = packet.rtBuddyPayload

                rtBuddyManager.handlePacket(packet)

                when (rtBuddyPayload.descriptor) {
                    RTBuddyDescriptor.SENSOR_DATA_WX -> {
                        val sensorDataWxBuddyPayload = rtBuddyPayload as SensorDataWxBuddyPayload
                        val data = sensorDataWxBuddyPayload.data

                        handleSensorData(data)
                    } else -> {
                        Log.d(TAG, "Unhandled descriptor: ${rtBuddyPayload.descriptor}")
                    }
                }

//                device.updateState {
//                    it.copy(
//                        aacpPackets = it.aacpPackets + packet
//                    )
//                }
            }

            MessageOpcode.MAGIC_KEYS_RESPONSE -> {
                val packet = MagicKeyResponsePacket.parse(packet)

                device.updateState {
                    it.copy(magicKeys = packet.magicKeys)
                }

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.STEM_PRESS -> {
                val packet = try { StemPressPacket.parse(packet) } catch (_: Exception) { null }

                if (packet != null) {
                    CoroutineScope(Dispatchers.IO).launch {
                        device.emitEvent(
                            AppleEvent.StemPress(
                                pressType = packet.stemPressType,
                                bud = packet.stemPressBud
                            )
                        )
                    }

                    device.updateState {
                        it.copy(
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                }
            }

            MessageOpcode.AUDIO_SOURCE -> {
                try {
                    val packet = AudioSourcePacket.parse(packet)

                    device.updateState {
                        it.copy(
                            audioSource = packet.audioSource,
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing audio source response: ${e.message}")
                }
            }

            MessageOpcode.CONNECTED_DEVICES -> {
                try {
                    val packet = ConnectedDevicesPacket.parse(packet)

                    device.updateState {
                        it.copy (
                            connectedDevices = packet.connectedDevices,
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing connected devices response: ${e.message}")
                }
            }

            MessageOpcode.SMART_ROUTING_RESPONSE -> {
                val packetString = packet.decodeToString()
                val sender =
                    packet.sliceArray(6..11).reversedArray().joinToString(":") { "%02X".format(it) }

                // if (connectedDevices.find { it.mac == sender }?.type == null && packetString.contains("btName")) {
                //     val nameStartIndex = packetString.indexOf("btName") + 8
                //     val nameEndIndex = if (packetString.contains("other")) (packetString.indexOf("otherDevice") - 1) else (packetString.indexOf("nearbyAudio") - 1)
                //     val name = packet.sliceArray(nameStartIndex..nameEndIndex).decodeToString()
                //     connectedDevices.find { it.mac == sender }?.type = name
                //     Log.d(TAG, "Device $sender is named $name")
                // } // doesn't work, it's different for Mac and iPad. just hardcoding for now
                if ("iPad" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "iPad"
                } else if ("Mac" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "Mac"
                } else if ("iPhone" in packetString) { // not sure if this is it - don't have an iphone
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "iPhone"
                } else if ("Linux" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "Linux"
                } else if ("Android" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "Android"
                }
                Log.i(TAG, "Smart Routing Response from $sender: $packetString, type: ${device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type}")
                if (packetString.contains("SetOwnershipToFalse")) {
                    CoroutineScope(Dispatchers.IO).launch {
                        device.emitEvent(
                            AppleEvent.OwnershipToFalseRequest(
                                sender = sender,
                                reverseTapped = packetString.contains("ReverseBannerTapped")
                            )
                        )
                    }
                }
                if (packetString.contains("ShowNearbyUI")) {
                    CoroutineScope(Dispatchers.IO).launch {
                        device.emitEvent(
                            AppleEvent.ShowNearbyUi(
                                sender = sender
                            )
                        )
                    }
                }

                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.SMART_ROUTING_RESPONSE,
                    payload = packet.copyOfRange(6, packet.size)
                )

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.HEADPHONE_ACCOMMODATION -> {
                if (packet.size != 140) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet of unexpected size: ${packet.size}, expected 140"
                    )
                    return
                }
                if (packet[6] != 0x84.toByte()) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet with unexpected identifier: ${packet[6].toHexString()}, expected 0x84"
                    )
                    return
                }

                val eqOnMedia = (packet[10] == 0x01.toByte())
                val eqOnPhone = (packet[11] == 0x01.toByte())
                // there are 4 eqs. i am not sure what those are for, maybe all 4 listening modes, or maybe phone+media left+right, but then there shouldn't be another flag for phone/media visible. just directly the EQ... weird.
                // the EQs are little endian floats
                val eq1 = ByteBuffer.wrap(packet, 12, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 44, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 76, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 108, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

                // for now, taking just the first EQ
                val eqData = FloatArray(8) { i -> eq1.get(i) }

                Log.d(
                    TAG,
                    "EQ Data set to: ${eqData.toList()}, eqOnPhone: $eqOnPhone, eqOnMedia: $eqOnMedia"
                )

                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.HEADPHONE_ACCOMMODATION,
                    payload = packet.copyOfRange(6, packet.size)
                )

                device.updateState {
                    it.copy(
                        headphoneAccommodation = eqData,
                        headphoneAccommodationEnabledForMedia = eqOnMedia,
                        headphoneAccommodationEnabledForPhone = eqOnPhone,
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.INFORMATION -> {
                val informationPacket = InformationPacket.parse(packet)

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + informationPacket
                    )
                }
                device.updateMetadata { informationPacket.metadata }
            }

            MessageOpcode.CUSTOM_EQ -> {
                try {
                    val customEqPacket = CustomEqPacket.parse(packet)

                    val customEq = customEqPacket.customEq

                    device.updateState {
                        it.copy(
                            customEq = customEq,
                            aacpPackets = it.aacpPackets + customEqPacket
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse custom EQ packet", e)
                }
            }

            MessageOpcode.MICROPHONE_STREAM -> {
                try {
                    val frames = MicrophoneFrame.parsePacket(packet)
                    // Count on receipt, before dispatch. Queued decoder jobs are not
                    // evidence that the AirPods are still transmitting.
                    if (frames.isNotEmpty()) micPackets.incrementAndGet()
                    frames.forEach { frame ->
                        CoroutineScope(Dispatchers.IO).launch {
                            device.emitMicrophoneFrame(frame)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse microphoneState packet", e)
                }
            }

            MessageOpcode.MAC_ADDRESS -> {
                try {
                    val macAddress = packet.copyOfRange(6, 12).reversedArray().joinToString(":") { "%02X".format(it) }
                    val extra1 = packet[12]
                    val extra2 = packet[13]
                    Log.i(TAG, "Received MAC address packet: $macAddress, extra1: ${extra1.toHexString()}, extra2: ${extra2.toHexString()}")
                    device.updateState {
                        it.copy(
                            aacpPackets = it.aacpPackets + AACPPacket.createUnknownPacket(
                                opcode = MessageOpcode.MAC_ADDRESS,
                                payload = packet.copyOfRange(6, packet.size)
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse MAC address packet", e)
                }
            }

            MessageOpcode.CERTIFICATES -> {
                handleCertificatesFragment(packet.copyOfRange(6, packet.size))
            }

            MessageOpcode.GAPA_CHALLENGE -> {
                handleGapaResponse(packet.copyOfRange(6, packet.size))
            }

            MessageOpcode.UARP_DATA -> {
                if (packet.size >= 8) {
                    val declaredLen = (packet[6].toInt() and 0xFF) or
                        ((packet[7].toInt() and 0xFF) shl 8)
                    val available = (packet.size - 8).coerceAtLeast(0)
                    val msgLen = if (declaredLen in 1..available) declaredLen else available
                    if (msgLen > 0) {
                        val uarpMsg = packet.copyOfRange(8, 8 + msgLen)
                        uarpListeners.forEach { listener ->
                            runCatching { listener(uarpMsg) }
                        }
                    }
                }
            }

            else -> {
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.fromByte(opcode),
                    payload = packet.copyOfRange(6, packet.size)
                )
                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }
                Log.d(TAG, "Unhandled messageOpcode received: 0x${opcode.toHexString()}")
            }
        }
    }

    fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean {
        val controlCommand = ControlCommand(ControlCommandIdentifier.fromByte(identifier) ?: return false, value)

        val packet = ControlCommandPacket.create(controlCommand)

        device.updateState {
            it.copy(
                controlStates = it.controlStates.toMutableMap().apply {
                    put(ControlCommandIdentifier.fromByte(identifier) ?: return false, value)
                }
            )
        }

        return sendPacket(packet)
    }

    fun sendControlCommand(identifier: Byte, value: Byte): Boolean = sendControlCommand(identifier, byteArrayOf(value))
    fun sendControlCommand(identifier: Byte, value: Boolean): Boolean = sendControlCommand(identifier, if (value) byteArrayOf(0x01) else byteArrayOf(0x02))
    fun sendControlCommand(identifier: Byte, value: Int): Boolean = sendControlCommand(identifier, byteArrayOf(value.toByte()))

    fun sendRequestMagicKeys(type: Byte): Boolean {
        Log.d(TAG, "Requesting proximity keys of type: ${type.toString(16)}")

        val payload = byteArrayOf(type, 0x00)

        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.MAGIC_KEYS_REQUEST,
            payload
        )

        return sendPacket(packet)
    }

    /**
     * Sendet den AACP-Opcode `0x0014` (`CONNECT_PRIORITY_LIST`).
     *
     * Im iPhone-Capture (`bluetoothd-hci-latest.pklg`, t = 150,225 s) steht dieses Paket
     * genau in dem Fenster, in dem auch der BLE-Find-My-Austausch läuft:
     *
     * ```text
     * 04 00 04 00  14 00  02  A1 83 7E A4 4E FC  CC AA A3 AE C0 30
     *                     cnt  └─ Adresse 1 ───┘└─ Adresse 2 ───┘
     * ```
     *
     * Aufbau der Nutzlast: `[Anzahl][Adresse × Anzahl]`, jede Adresse 6 Byte little-endian.
     *
     * @param macAddresses Adressen im Format `AA:BB:CC:DD:EE:FF`. Ungültige Einträge
     *   werden verworfen; ohne gültige Adresse wird nichts gesendet.
     */
    fun sendConnectPriorityList(macAddresses: List<String>): Boolean {
        val macRegex = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
        val valid = macAddresses.filter { macRegex.matches(it) }.distinct()
        if (valid.isEmpty()) {
            Log.w(TAG, "CONNECT_PRIORITY_LIST übersprungen: keine gültige Adresse vorhanden")
            return false
        }

        val buffer = ByteBuffer.allocate(1 + valid.size * 6)
        buffer.put(valid.size.toByte())
        valid.forEach { mac ->
            buffer.put(mac.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray())
        }

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.CONNECT_PRIORITY_LIST,
            payload = buffer.array()
        )
        Log.i(TAG, "Sende CONNECT_PRIORITY_LIST (0x0014) mit ${valid.size} Adresse(n): $valid")
        return sendPacket(packet)
    }

    // ────────────────────── GAPA-Authentifizierung (0x0026 / 0x002c) ────────────────

    /**
     * Fragt die Zertifikatskette der AirPods an (AACP `0x0026`).
     *
     * Aus dem iPhone-Capture (t = 128,192 s):
     * `04 00 04 00 26 00` — leere Nutzlast. Die AirPods antworten mit `0x0027`
     * in mehreren Fragmenten (1013 + 372 + 30 Byte).
     */
    fun sendCertificatesRequest(): Boolean {
        certificateFragments.clear()
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.CERTIFICATES_REQUEST,
            payload = byteArrayOf()
        )
        Log.i(TAG, "Sende CERTIFICATES_REQUEST (0x0026)")
        return sendPacket(packet)
    }

    /**
     * Sendet einen GAPA-Challenge (AACP `0x002c`) und merkt die Nonce für die Prüfung.
     *
     * Aufbau aus dem Capture (t = 128,420 s):
     * `04 00 04 00 2c 00 01 01 20 00 <32-Byte-Nonce>`
     *
     * Die AirPods antworten mit `02 02 48 00 <DER-ECDSA-Signatur>`.
     */
    fun sendGapaChallenge(nonce: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }): Boolean {
        if (nonce.size != 32) {
            Log.w(TAG, "GAPA_CHALLENGE übersprungen: Nonce muss 32 Byte sein, ist ${nonce.size}")
            return false
        }
        gapaNonce = nonce.copyOf()
        gapaVerification = null

        val buffer = ByteBuffer.allocate(4 + nonce.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(byteArrayOf(0x01, 0x01))
        buffer.putShort(nonce.size.toShort())
        buffer.put(nonce)

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.GAPA_CHALLENGE,
            payload = buffer.array()
        )
        Log.i(TAG, "Sende GAPA_CHALLENGE (0x002c), nonce=redigiert (${nonce.size} B)")
        return sendPacket(packet)
    }

    /**
     * Verarbeitet ein `0x0027`-Fragment.
     *
     * Nutzlast-Layout (gegen den Capture geprüft):
     * `[0]` letztes Fragment · `[1]` Fragmentindex · `[2]` Fragmentanzahl ·
     * `[3]` Namenslänge · `[4..]` Name · 2 Byte Länge (LE) · DER-Bytes
     */
    private fun handleCertificatesFragment(payload: ByteArray) {
        if (payload.size < 6) {
            Log.w(TAG, "CERTIFICATES: Nutzlast zu kurz (${payload.size} B)")
            return
        }
        val isLast = payload[0].toInt() != 0
        val fragmentIndex = payload[1].toInt() and 0xFF
        val nameLen = payload[3].toInt() and 0xFF
        if (payload.size < 4 + nameLen + 2) {
            Log.w(TAG, "CERTIFICATES: Namenslänge $nameLen passt nicht zur Nutzlast (${payload.size} B)")
            return
        }
        val name = String(payload, 4, nameLen, Charsets.US_ASCII)
        val dataLen = (payload[4 + nameLen].toInt() and 0xFF) or
            ((payload[5 + nameLen].toInt() and 0xFF) shl 8)
        val dataStart = 6 + nameLen
        val dataEnd = minOf(payload.size, dataStart + dataLen)
        val data = payload.copyOfRange(dataStart, dataEnd)

        val acc = certificateFragments.getOrPut(name) { ByteArrayOutputStream() }
        acc.write(data)
        Log.i(
            TAG,
            "CERTIFICATES frag name=$name idx=$fragmentIndex last=$isLast +${data.size} B " +
                "(gesamt ${acc.size()} B)"
        )

        if (isLast) {
            val der = acc.toByteArray()
            gapaCertificates = gapaCertificates + (name to der)
            logCertificateSummary(name, der)
        }
    }

    /**
     * Verarbeitet die GAPA-Antwort (`0x002c`): `[0..1]` Typ · `[2..3]` Länge (LE) · DER-Signatur.
     *
     * **Achtung:** die Längenangabe ist im Capture zwei Byte zu groß. Beispiel:
     * `02 02 48 00` kündigt 72 Byte an, die DER-Sequenz `30 44 02 20 … 02 20 …` ist aber
     * exakt 70 Byte lang. Deshalb wird die Länge aus dem DER-Header selbst gelesen — sonst
     * scheitert `Signature.verify` an den zwei anhängenden Füllbytes.
     */
    private fun handleGapaResponse(payload: ByteArray) {
        if (payload.size < 5) {
            Log.w(TAG, "GAPA: Nutzlast zu kurz (${payload.size} B)")
            return
        }
        val declaredLen = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
        val signature = extractDerSignature(payload, offset = 4)
            ?: payload.copyOfRange(4, minOf(payload.size, 4 + declaredLen)).also {
                Log.w(TAG, "GAPA: kein DER-Header gefunden, nutze angekündigte $declaredLen B")
            }

        Log.i(
            TAG,
            "GAPA-Antwort: ${signature.size} B Signatur (angekündigt $declaredLen B) = " +
                signature.toHexString()
        )

        val nonce = gapaNonce
        if (nonce == null) {
            gapaVerification = "keine Nonce gespeichert"
            Log.w(TAG, "GAPA: ${gapaVerification}")
            return
        }

        val results = mutableListOf<String>()
        for ((name, der) in gapaCertificates) {
            val cert = try {
                CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            } catch (e: Exception) {
                results += "$name nicht lesbar (${e.message})"
                continue
            }
            results += verifyAgainstCandidates(name, cert, nonce, signature)
        }

        gapaVerification = if (results.isEmpty()) "kein Zertifikat vorhanden" else results.joinToString(" | ")
        Log.i(TAG, "GAPA-Prüfung: $gapaVerification")
    }

    /**
     * Schneidet die DER-Sequenz exakt zu: liest das Längenbyte nach `30` und berechnet die
     * Gesamtlänge. Kurzform (< 0x80) und Langform (0x81/0x82) werden unterstützt.
     */
    private fun extractDerSignature(buffer: ByteArray, offset: Int): ByteArray? {
        if (offset + 2 > buffer.size) return null
        if (buffer[offset] != 0x30.toByte()) return null

        var index = offset + 1
        val first = buffer[index].toInt() and 0xFF
        val contentLen: Int
        if (first and 0x80 == 0) {
            contentLen = first
            index += 1
        } else {
            val lengthBytes = first and 0x7F
            if (lengthBytes == 0 || index + lengthBytes >= buffer.size) return null
            var length = 0
            for (i in 1..lengthBytes) {
                length = (length shl 8) or (buffer[index + i].toInt() and 0xFF)
            }
            index += 1 + lengthBytes
            contentLen = length
        }

        val headerLen = index - offset
        val total = headerLen + contentLen
        if (offset + total > buffer.size) return null
        return buffer.copyOfRange(offset, offset + total)
    }

    /**
     * Probiert mehrere Kandidaten für die signierten Daten durch. Im Capture ist nicht
     * dokumentiert, worüber die AirPods signieren — deshalb empirisch ermitteln.
     */
    private fun verifyAgainstCandidates(
        name: String,
        cert: X509Certificate,
        nonce: ByteArray,
        signature: ByteArray
    ): String {
        val header = byteArrayOf(0x01, 0x01, 0x20, 0x00)
        val candidates: List<Pair<String, ByteArray>> = listOf(
            "nonce" to nonce,
            "header+nonce" to (header + nonce),
            "nonce+header" to (nonce + header),
            "nonce umgekehrt" to nonce.reversedArray(),
            "voller Request" to (byteArrayOf(0x2c, 0x00) + header + nonce)
        )

        for ((label, data) in candidates) {
            try {
                val verifier = Signature.getInstance("SHA256withECDSA")
                verifier.initVerify(cert.publicKey)
                verifier.update(data)
                if (verifier.verify(signature)) {
                    return "SHA256withECDSA OK über $label ($name)"
                }
            } catch (_: Exception) {
                // nächster Kandidat
            }
        }
        return "kein Kandidat verifiziert ($name)"
    }

    private fun logCertificateSummary(name: String, der: ByteArray) {
        try {
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            Log.i(TAG, "cert[$name] subject=${cert.subjectX500Principal.name}")
            Log.i(TAG, "cert[$name] issuer=${cert.issuerX500Principal.name}")
            Log.i(TAG, "cert[$name] notAfter=${cert.notAfter} keyAlg=${cert.publicKey.algorithm}")
        } catch (e: Exception) {
            Log.w(TAG, "cert[$name] keine X.509-Struktur (${der.size} B): ${e.message}")
        }
    }

    fun sendNotificationRequest(): Boolean {
        // note to self #1: third byte is 0xfd when ear detection is disabled
        // note to self #2: this can be sent any time, not just at the start of the aacp connection
        val payload = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.REQUEST_NOTIFICATIONS,
            payload
        )

        return sendPacket(packet)
    }

    // todo: implement adaptive volume
    fun sendSourceFeatureCapabilities(): Boolean {
        val payload = byteArrayOf(0xd7.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SOURCE_FEATURE_CAPABILITIES,
            payload
        )
        return sendPacket(packet)
    }

    fun connectService4(): Boolean {
        val payload = byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val packet = AACPPacket.createUnknownPacket(
            type = AACPPacketType.CONNECT,
            opcode = ConnectOpcode.SOMETHING,
            payload = payload,
        )

        return sendPacket(packet)
    }

    fun setSensorServiceReportInterval(sensorServiceType: SensorServiceType, interval: Duration): Boolean = rtBuddyManager.setSensorServiceReportInterval(sensorServiceType, interval)

    fun sendRename(name: String): Boolean {
        val packet = RenamePacket.create(name)

        device.updateMetadata {
            it.copy(
                name = name
            )
        }

        return sendPacket(packet)
    }

    fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            Log.w(
                TAG,
                "Invalid MAC address format, got: selfMacAddress=$selfMacAddress, targetMacAddress=$targetMacAddress"
            )
            return false
        }

        Log.d(TAG, "SELFMAC: ${selfMacAddress}, TARGETMAC: $targetMacAddress")
        Log.d(TAG, "Sending Media Information packet to $targetMacAddress")

        val buffer = ByteBuffer.allocate(116)

        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x6C, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A))
        buffer.put("playingApp".toByteArray())
        buffer.put(0x42)
        buffer.put("NA".toByteArray())
        buffer.put(0x52)
        buffer.put("hostStreamingState".toByteArray())
        buffer.put(0x42)
        buffer.put("NO".toByteArray())
        buffer.put(0x49)
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x58)
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendHijackRequest(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            Log.w(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Request packet to ${connectedDevice.macAddress}")
                success = sendPacket(createHijackRequestPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackRequestPacket(targetMacAddress: String): AACPPacket {
        val buffer = ByteBuffer.allocate(106)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x62, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x48)
        buffer.put("Hijackv2".toByteArray())
        buffer.put(0x51)
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01, 0x5F))
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA5.toByte())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return packet
    }

    fun sendMediaInformataion(selfMacAddress: String, streamingState: Boolean = false): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.d(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }
        Log.d(TAG, "SELFMAC: $selfMacAddress")
        val targetMac = device.state.value.connectedDevices.find { it.macAddress.value != selfMacAddress }?.macAddress
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Media Information packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Media Information packet to $targetMac")

        val buffer = ByteBuffer.allocate(138)
        buffer.put(
            targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(
            byteArrayOf(
                0x82.toByte(), // related to the length
                0x00
            )
        )
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A)) // unknown, constant
        buffer.put("PlayingApp".toByteArray())
        buffer.put(byteArrayOf(0x56)) // 'V', seems like an identifier or a separator
        buffer.put("com.google.ios.youtube".toByteArray()) // package name, hardcoding for now, aforementioned reason
        buffer.put(byteArrayOf(0x52)) // 'R'
        buffer.put("HostStreamingState".toByteArray())
        buffer.put(byteArrayOf(0x42)) // 'B'
        buffer.put((if (streamingState) "YES" else "NO").toByteArray()) // streaming state
        buffer.put(0x49) // 'I'
        buffer.put("btAddress".toByteArray()) // self MAC
        buffer.put(0x51) // 'Q'
        buffer.put(selfMacAddress.toByteArray()) // self MAC
        buffer.put("btName".toByteArray()) // self name
        buffer.put(0x47) // 'D'
        buffer.put("Android".toByteArray()) // if set to iPad, shows "Moved to iPad", but most likely we're running on a phone. setting to anything else of the same length will show iPhone instead.
        buffer.put(0x58) // 'X'
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendSmartRoutingShowUI(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }

        val targetMac = device.state.value.connectedDevices.find { it.macAddress.value != selfMacAddress }?.macAddress
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Smart Routing Show UI packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Smart Routing Show UI packet to $targetMac")

        val buffer = ByteBuffer.allocate(134)
        buffer.put(
            targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x7E, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE6.toByte(), 0x5B))
        buffer.put("SmartRoutingKeyShowNearbyUI".toByteArray())
        buffer.put(0x01) // separator?
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(0x31, 0x2D)
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reasonHhijackv2".toByteArray())
        buffer.put(0x51.toByte())
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(0xA2.toByte())
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA2.toByte())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendHijackReversed(selfMacAddress: String): Boolean {
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Reversed packet to ${connectedDevice.macAddress}")
                success = sendPacket(createHijackReversedPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackReversedPacket(targetMacAddress: String): AACPPacket {
        val buffer = ByteBuffer.allocate(97)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x59, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE3.toByte()))
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x59)
        buffer.put("audioRoutingShowReverseUI".toByteArray())
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x53)
        buffer.put("ReverseBannerTapped".toByteArray())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return packet
    }

    fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(
                TAG,
                "Invalid MAC address format, got: selfMacAddress=$selfMacAddress, targetMacAddress=$targetMacAddress"
            )
            return false
        }
        Log.d(TAG, "Sending Add TiPi Device packet to $targetMacAddress")

        val buffer = ByteBuffer.allocate(90)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x52, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x48) // 'H'
        buffer.put("idleTime".toByteArray())
        buffer.put(byteArrayOf(0x08, 0x47))
        buffer.put("newTipi".toByteArray())
        buffer.put(byteArrayOf(0x01, 0x49))
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x50)
        buffer.put("nearbyAudioScore".toByteArray())
        buffer.put(byteArrayOf(0x0E))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendRawGesturesConfig(
        singlePressCustomized: Boolean = false,
        doublePressCustomized: Boolean = false,
        triplePressCustomized: Boolean = false,
        longPressCustomized: Boolean = false
    ): Boolean {
        val value = (
            (if (singlePressCustomized) 0x01 else 0) or
            (if (doublePressCustomized) 0x02 else 0) or
            (if (triplePressCustomized) 0x04 else 0) or
            (if (longPressCustomized) 0x08 else 0)
        ).toByte()

        return sendControlCommand(
            ControlCommandIdentifier.RAW_GESTURES_CONFIG.value, value
        )
    }

    fun sendPhoneMediaEQ(eq: FloatArray, phone: Byte = 0x02.toByte(), media: Byte = 0x02.toByte()) {
        if (eq.size != 8) throw IllegalArgumentException("EQ must be 8 floats")
        val header = byteArrayOf(
            0x84.toByte(),
            0x00.toByte(),
            0x02.toByte(),
            0x02.toByte(),
            phone,
            media
        )
        val buffer = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        for (block in 0..3) {
            for (i in 0..7) {
                buffer.putFloat(eq[i])
            }
        }

        val payload = header + buffer.array()

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.HEADPHONE_ACCOMMODATION,
            payload = payload
        )

        sendPacket(packet)

        device.updateState {
            it.copy(
                headphoneAccommodation = eq.copyOf(),
                headphoneAccommodationEnabledForMedia = media == 0x01.toByte(),
                headphoneAccommodationEnabledForPhone = phone == 0x01.toByte()
            )
        }
    }

    fun sendCountryCode() {
        val payload = byteArrayOf(
            0x00, 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SET_COUNTRY_CODE,
            payload = payload
        )

        sendPacket(packet)
    }

    fun disconnect() {
        synchronized(micLock) { micGeneration++ }
        try {
            socket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing socket", e)
        }
        Log.i(TAG, "disconnected")
        socket = null
        device.updateState {
            it.copy(
                battery = it.battery.map { battery ->
                    battery.copy(
                        status = BatteryStatus.DISCONNECTED
                    )
                }.toSet(),
                connectedDevices = emptyList(),
                controlStates = emptyMap(),
                aacpPackets = emptyList(),
                headTrackingState = BuddyState.INACTIVE,
                hrmState = BuddyState.INACTIVE,
                currentHeartRate = null
            )
        }
    }

    fun setCustomEq(customEq: CustomEq): Boolean {
        device.updateState {
            it.copy(
                customEq = customEq
            )
        }

        val payload = customEq.toAACPPayload()

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.CUSTOM_EQ,
            payload = payload
        )

        return sendPacket(packet)
    }

    fun requestMicrophoneStream(): Boolean = synchronized(micLock) {
        micGeneration++
        val payload = byteArrayOf(
            0x00, 0x00,
            0x09, 0x00, // length
            0x00, 0x01,
            0x82.toByte(), 0x00,
            0x00, 0x00,
            0x04, 0x96.toByte(),
            0x00
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        sendPacket(packet)
    }

    fun endMicrophoneStream(verifyStop: Boolean = false): Boolean = synchronized(micLock) {
        val generation = ++micGeneration
        val link = socket
        val sent = sendMicrophoneStop()
        if (verifyStop && link != null) {
            CoroutineScope(Dispatchers.IO).launch {
                // Ignore buffered packets first, then check for sustained traffic.
                delay(200L)
                val baseline = micPackets.get()
                delay(300L)
                val late = micPackets.get() - baseline
                synchronized(micLock) {
                    if (generation != micGeneration || link !== socket || !link.isConnected ||
                        device.state.value.recordingState.isRecording) return@launch
                    val retry = !sent || late >= 2L
                    val ok = if (retry) sendMicrophoneStop() else sent
                    Log.i("LibrePodsVoipRoute", "Post-call stereo: lateMicPackets=$late retry=$retry sent=$ok")
                }
                delay(250L)
                val after = micPackets.get()
                delay(500L)
                synchronized(micLock) {
                    if (generation != micGeneration || link !== socket) return@launch
                    Log.i("LibrePodsVoipRoute", "Post-call stereo: residualMicPackets=${micPackets.get() - after} primary=${device.state.value.primaryComponent}")
                }
            }
        }
        sent
    }

    private fun sendMicrophoneStop(): Boolean {
        val payload = byteArrayOf(
            0x00, 0x00,
            0x02, 0x00, // length
            0x03, 0x01
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        return sendPacket(packet)
    }

    fun parseCapabilitiesResponse(packet: ByteArray): Set<CapabilityEntry> {
        require(packet.size >= 7) { "Packet too short" }
        require(packet[4] == MessageOpcode.CAPABILITIES.value) {
            "Not a capabilities packet"
        }

        var offset = 6
        val capabilityCount = packet[offset++].toInt() and 0xFF

        val capabilities = mutableSetOf<CapabilityEntry>()

        repeat(capabilityCount) {
            if (offset >= packet.size) {
                throw IllegalArgumentException("Unexpected end of packet")
            }

            val capabilityId = packet[offset++]
            val capability = Capability.fromByte(capabilityId)
                ?: throw IllegalArgumentException(
                    "Unknown capability 0x%02X".format(capabilityId.toInt() and 0xFF)
                )

            if (offset + capability.valueSize > packet.size) {
                throw IllegalArgumentException("Truncated packet")
            }

            capabilities += CapabilityEntry(
                capability,
                packet.copyOfRange(offset, offset + capability.valueSize)
            )

            offset += capability.valueSize
        }

        for (capability in capabilities) {
            Log.d(
                TAG,
                "Capability: ${capability.capability.name} - ${capability.value.joinToString(" ")}"
            )
        }

        return capabilities
    }

    /**
     * Whether the fixed ear axis is mirrored for the bud that is primary now (per-bud preference,
     * see ShizukuHeadTracker.mirrorEarLeft/Right). Read every frame, so a primary swap applies at once.
     */
    private fun poseMirrorEar(): Boolean = when (device.state.value.primaryComponent) {
        DeviceComponent.LEFT -> ShizukuHeadTracker.mirrorEarLeft
        DeviceComponent.RIGHT -> ShizukuHeadTracker.mirrorEarRight
        else -> false
    }

    private var poseRef: FloatArray? = null
    private var poseBasis: Array<FloatArray>? = null
    private val poseCal = ArrayList<FloatArray>()
    private val poseCalAccel = FloatArray(3)
    private var poseCalRetries = 0
    private var poseUp: FloatArray? = null
    private var poseBasisMirror = false

    private companion object PoseAxes {
        const val POSE_CAL_FRAMES = 12
        const val POSE_CAL_MAX_RETRIES = 5
        const val POSE_CAL_STILL_RAD = 0.105f
        private fun norm(v: FloatArray): FloatArray {
            val n = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            return floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
        }
        val YAW_AXIS: FloatArray = norm(floatArrayOf(-0.726f, 0.680f, 0.106f))
        val PITCH_AXIS: FloatArray = run {
            val p = floatArrayOf(-0.091f, -0.172f, 0.981f)
            val d = p[0] * YAW_AXIS[0] + p[1] * YAW_AXIS[1] + p[2] * YAW_AXIS[2]
            norm(floatArrayOf(p[0] - d * YAW_AXIS[0], p[1] - d * YAW_AXIS[1], p[2] - d * YAW_AXIS[2]))
        }
        // head x = -PITCH, head z = -YAW, head y = z cross x = YAW cross PITCH
        val ROLL_AXIS: FloatArray = floatArrayOf(
            YAW_AXIS[1] * PITCH_AXIS[2] - YAW_AXIS[2] * PITCH_AXIS[1],
            YAW_AXIS[2] * PITCH_AXIS[0] - YAW_AXIS[0] * PITCH_AXIS[2],
            YAW_AXIS[0] * PITCH_AXIS[1] - YAW_AXIS[1] * PITCH_AXIS[0]
        )
        // Head +x (right ear) in sensor coords; the gravity-aligned frame only uses its horizontal part.
        val EAR_AXIS: FloatArray = floatArrayOf(-PITCH_AXIS[0], -PITCH_AXIS[1], -PITCH_AXIS[2])
        val EAR_AXIS_MIRRORED: FloatArray = HeadFrame.mirrored(EAR_AXIS)
    }
    private var poseLogCount = 0

    /** Dämpft die Herzfrequenz-Logs (kommt im Sekundentakt). */
    private var hrLogCount = 0
    // HID discontinuity counter (uint8); 1 until the first recenter, as before.
    private var poseDiscontinuity = 1
    private val poseTempest = TempestRecenter()

    fun recenterPose() {
        // Output jumps back to ~zero after recalibration: tell the consumer (HID spec).
        if (poseRef != null) poseDiscontinuity = TempestRecenter.nextDiscontinuity(poseDiscontinuity)
        poseTempest.reset()
        poseRef = null
        poseBasis = null
        poseUp = null
        poseCal.clear()
        poseCalAccel.fill(0f)
        poseCalRetries = 0
    }

    private fun handleSensorData(data: SensorDataWX) {
        if (data.hasCommand()) {
            when (data.command.service) {
                SensorServiceType.ACTIVITY,
                SensorServiceType.CMA,
                SensorServiceType.DEVMOTION6 -> {
                    val payload = data.command.payload.toByteArray()

                    if (payload.size != 58) {
                        Log.w(
                            TAG,
                            "Unexpected payload size for ACTIVITY/DEVMOTION6: ${payload.size}, payload: ${payload.toHexString()}"
                        )
                        return
                    }

                    fun i16(offset: Int): Int =
                        (payload[offset].toInt() and 0xFF) or
                            ((payload[offset + 1].toInt() and 0xFF) shl 8)
                                .let { value ->
                                    if (value and 0x8000 != 0) value - 0x10000 else value
                                }

                    if (device.state.value.headTrackingState != BuddyState.ACTIVE) {
                        device.updateState {
                            it.copy(
                                headTrackingState = BuddyState.ACTIVE
                            )
                        }
                    }

                    val vertical = i16(device.settings.value.headGesturesVerticalOffset)
                    val horizontal = i16(device.settings.value.headGesturesHorizontalOffset)

                    HeadTracking.addAccel(vertical.toFloat(), horizontal.toFloat())

                    // EXPERIMENTAL: spatial-audio head tracking via a Shizuku-privileged
                    // virtual uhid head tracker. See HEADTRACKING_FORK_NOTES.md.
                    val telemetryActive = HeadPoseTelemetry.active
                    if (ShizukuHeadTracker.enabled || telemetryActive) {
                        // Payload carries a unit quaternion: x@20 y@22 z@24 (int16 LE /32768),
                        // w implied >= 0. Send rotation relative to the first frame as a
                        // rotation vector (rad) in the Android head frame (x right, y forward,
                        // z up), scaled so 32768 == pi, per the HID head tracker spec.
                        val qx0 = i16(20) / 32768f
                        val qy0 = i16(22) / 32768f
                        val qz0 = i16(24) / 32768f
                        val vn = qx0 * qx0 + qy0 * qy0 + qz0 * qz0
                        if (vn < 0.01f || vn > 1.01f) return
                        val qw0 = kotlin.math.sqrt(maxOf(0f, 1f - vn))
                        val qn = kotlin.math.sqrt(qw0 * qw0 + vn)
                        val qw = qw0 / qn; val qx = qx0 / qn; val qy = qy0 / qn; val qz = qz0 / qn
                        val cur = floatArrayOf(qw, qx, qy, qz)
                        // Neutral pose = hemisphere-aligned mean of POSE_CAL_FRAMES still frames;
                        // restart the window if the head moves, up to POSE_CAL_MAX_RETRIES times.
                        var ref = poseRef ?: run {
                            val first = poseCal.firstOrNull()
                            if (first != null) {
                                val d = kotlin.math.abs(
                                    first[0] * qw + first[1] * qx + first[2] * qy + first[3] * qz
                                ).coerceIn(0f, 1f)
                                if (2f * kotlin.math.acos(d) > POSE_CAL_STILL_RAD &&
                                    poseCalRetries < POSE_CAL_MAX_RETRIES
                                ) {
                                    poseCal.clear()
                                    poseCalAccel.fill(0f)
                                    poseCalRetries++
                                }
                            }
                            poseCal.add(cur)
                            poseCalAccel[0] += i16(44); poseCalAccel[1] += i16(46); poseCalAccel[2] += i16(48)
                            if (poseCal.size < POSE_CAL_FRAMES) return
                            val f0 = poseCal[0]
                            val acc = FloatArray(4)
                            for (q in poseCal) {
                                val sg = if (f0[0] * q[0] + f0[1] * q[1] + f0[2] * q[2] + f0[3] * q[3] < 0f) -1f else 1f
                                for (i in 0..3) acc[i] += sg * q[i]
                            }
                            val an = kotlin.math.sqrt(acc[0] * acc[0] + acc[1] * acc[1] + acc[2] * acc[2] + acc[3] * acc[3])
                            val avg = floatArrayOf(acc[0] / an, acc[1] / an, acc[2] / an, acc[3] / an)
                            val n = poseCal.size.toFloat()
                            poseUp = floatArrayOf(poseCalAccel[0] / n, poseCalAccel[1] / n, poseCalAccel[2] / n)
                            poseCal.clear()
                            poseCalAccel.fill(0f)
                            poseCalRetries = 0
                            poseRef = avg
                            avg
                        }
                        // Optional (off by default): Apple-style bleed-to-zero, see TempestRecenter.
                        if (ShizukuHeadTracker.appleRecenter) {
                            ref = poseTempest.update(
                                android.os.SystemClock.elapsedRealtimeNanos(),
                                TempestRecenter.gyroRateRadS(i16(26), i16(28), i16(30)),
                                cur, ref
                            )
                            poseRef = ref
                            if (poseTempest.rezeroStarted) {
                                Log.i(TAG, "pose re-zero after quiescence (#${poseTempest.rezeroCount})")
                                if (TempestConstants.BUMP_DISCONTINUITY_ON_REZERO) {
                                    poseDiscontinuity = TempestRecenter.nextDiscontinuity(poseDiscontinuity)
                                }
                            }
                        }
                        // rel = conj(ref) * q
                        val rw = ref[0] * qw + ref[1] * qx + ref[2] * qy + ref[3] * qz
                        var rx = ref[0] * qx - ref[1] * qw - ref[2] * qz + ref[3] * qy
                        var ry = ref[0] * qy + ref[1] * qz - ref[2] * qw - ref[3] * qx
                        var rz = ref[0] * qz - ref[1] * qy + ref[2] * qx - ref[3] * qw
                        var w = rw
                        if (w < 0f) { w = -w; rx = -rx; ry = -ry; rz = -rz }
                        val s = kotlin.math.sqrt(rx * rx + ry * ry + rz * rz)
                        val angle = 2f * kotlin.math.atan2(s, w)
                        val k = if (s > 1e-6f) angle / s else 0f
                        val scale = 32768f / Math.PI.toFloat()
                        val vx = rx * k; val vy = ry * k; val vz = rz * k
                        // Axes measured on-device: turning left reads negative along YAW_AXIS,
                        // nodding down reads positive along PITCH_AXIS (sensor frame).
                        // Mirrored sensors (other bud): flip the ear axis, which inverts pitch and roll only.
                        val mirror = poseMirrorEar()
                        if (mirror != poseBasisMirror) { poseBasis = null; poseBasisMirror = mirror }
                        val basis = poseBasis ?: run {
                            // Head frame in sensor coords: x = ear axis (fixed), z = gravity-up from
                            // the accelerometer at the reference pose, y = z cross x.
                            val upAcc = poseUp ?: floatArrayOf(i16(44).toFloat(), i16(46).toFloat(), i16(48).toFloat())
                            val ax = upAcc[0]; val ay = upAcc[1]; val az = upAcc[2]
                            val an = kotlin.math.sqrt(ax * ax + ay * ay + az * az)
                            val up = if (an > 300f) floatArrayOf(ax / an, ay / an, az / an) else YAW_AXIS
                            val xh = if (mirror) PITCH_AXIS.copyOf() else floatArrayOf(-PITCH_AXIS[0], -PITCH_AXIS[1], -PITCH_AXIS[2])
                            val d = up[0] * xh[0] + up[1] * xh[1] + up[2] * xh[2]
                            val zs = norm(floatArrayOf(up[0] - d * xh[0], up[1] - d * xh[1], up[2] - d * xh[2]))
                            val zh = floatArrayOf(-zs[0], -zs[1], -zs[2])
                            val yh = floatArrayOf(
                                zh[1] * xh[2] - zh[2] * xh[1],
                                zh[2] * xh[0] - zh[0] * xh[2],
                                zh[0] * xh[1] - zh[1] * xh[0]
                            )
                            arrayOf(xh, yh, zh).also { poseBasis = it }
                        }
                        // Default: relative rotation in the quaternion's gravity-aligned world frame,
                        // projected on z = up, x = horizontal ear axis (HeadFrame). The legacy sensor-frame
                        // basis above stays for A/B (spatial_head_tracking_legacy_frame) and as the fallback
                        // when the ear axis is near vertical.
                        val worldBasis = if (ShizukuHeadTracker.legacyFrame) null else HeadFrame.basis(ref, if (mirror) EAR_AXIS_MIRRORED else EAR_AXIS)
                        val head = worldBasis?.let { HeadFrame.project(HeadFrame.relRotVecWorld(ref, cur), it) }
                        val hx = if (head != null) head[0] else vx * basis[0][0] + vy * basis[0][1] + vz * basis[0][2]
                        val hy = if (head != null) head[1] else vx * basis[1][0] + vy * basis[1][1] + vz * basis[1][2]
                        val hz = if (head != null) head[2] else vx * basis[2][0] + vy * basis[2][1] + vz * basis[2][2]
                        fun raw(v: Float) = (v * scale).toInt().coerceIn(-32767, 32767)
                        if (++poseLogCount % 25 == 1) {
                            Log.i(TAG, "pose head(rad) x=$hx y=$hy z=$hz")
                        }
                        val sx = raw(hx); val sy = raw(hy); val sz = raw(hz)
                        // Gyro at payload [26:32] is in the same sensor frame as the quaternion
                        // (fit R^2 0.999 on a 65 s capture). ~1/512 rad/s per LSB; the HID field is
                        // 1/1024 rad/s per LSB, so raw = 2 * LSB, rotated into the head frame.
                        val gx = i16(26).toFloat(); val gy = i16(28).toFloat(); val gz = i16(30).toFloat()
                        fun vel(b: FloatArray) = ((gx * b[0] + gy * b[1] + gz * b[2]) * 2f).toInt().coerceIn(-32767, 32767)
                        // New frame: sensor -> world with the current attitude, then onto the neutral head axes.
                        val headRate = worldBasis?.let { HeadFrame.headRate(cur, floatArrayOf(gx, gy, gz), it) }
                        fun velOut(i: Int) =
                            if (headRate != null) (headRate[i] * 2f).toInt().coerceIn(-32767, 32767) else vel(basis[i])
                        ShizukuHeadTracker.sendPose(sx, sy, sz, velOut(0), velOut(1), velOut(2), poseDiscontinuity)
                        if (telemetryActive) {
                            HeadPoseTelemetry.publish(
                                HeadPoseSample(
                                    seq = HeadPoseTelemetry.nextSeq(),
                                    elapsedNanos = android.os.SystemClock.elapsedRealtimeNanos(),
                                    qw = qw, qx = qx, qy = qy, qz = qz,
                                    ax = i16(44), ay = i16(46), az = i16(48),
                                    headX = hx, headY = hy, headZ = hz,
                                    sentRx = sx, sentRy = sy, sentRz = sz
                                ),
                                payload
                            )
                        }
                    }
                }

                SensorServiceType.HEARTRATE,
                SensorServiceType.HEARTRATEv2 -> {
                    val payload = data.command.payload.toByteArray()
                    val timestamp = Clock.System.now()
                    if (payload.size == 18) {
                        if (payload[17].toInt() != 0) {
                            Log.i(
                                TAG,
                                "Skipping payload: ${payload.toHexString()}"
                            )
                            return
                        }

                        val heartRate = payload[1].toInt() and 0xFF

                        if (device.state.value.hrmState != BuddyState.ACTIVE) {
                            device.updateState {
                                it.copy(
                                    hrmState = BuddyState.ACTIVE
                                )
                            }
                        }

                        // Nur gedämpft loggen: kommt im Sekundentakt und verbraucht sonst
                        // die Log-Quote des Prozesses (echte Ereignisse fallen dann weg).
                        if (++hrLogCount % 20 == 1) {
                            Log.i(TAG, "hr: $heartRate bpm")
                        }

                        val heartRateSample = HeartRateSample(
                            bpm = heartRate,
                            timestamp = timestamp
                        )

                        device.updateState {
                            it.copy(
                                currentHeartRate = heartRateSample
                            )
                        }

                    } else {
                        Log.w(
                            TAG,
                            "Unexpected payload size for HEARTRATEv2: ${payload.size}, payload: ${payload.toHexString()}"
                        )
                    }
                }

                else -> {
                    val payload = data.command.payload.toByteArray()
                    Log.d(
                        TAG,
                        "Unhandled sensor command service: ${data.command.service}, payload: ${payload.toHexString()}"
                    )
                }
            }
        }
    }
}
