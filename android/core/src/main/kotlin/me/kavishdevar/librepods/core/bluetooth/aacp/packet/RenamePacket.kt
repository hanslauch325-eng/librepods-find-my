package me.kavishdevar.librepods.core.bluetooth.aacp.packet

import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.devices.PacketDestination

data class RenamePacket(
    val name: String,
    override val destination: PacketDestination = PacketDestination.DEVICE,
): AACPPacket {
    override val type: AACPPacketType = AACPPacketType.MESSAGE
    override val service: Byte = 0x04

    override val opcode = MessageOpcode.RENAME

    /**
     * Payload: `01 <length in bytes> <UTF-8 name> 00`.
     *
     * Important: the length previously used `name.length` — the **character** count — even
     * though `name.toByteArray()` (UTF-8) is transmitted. With umlauts, accents, or emoji,
     * the two differ, causing the AirPods to read the wrong length and drop the connection.
     *
     * Also capped at 255 bytes: calling `toByte()` on a larger value would overflow into a
     * negative byte and corrupt the frame.
     */
    override val payload: ByteArray = run {
        val nameBytes = name.toByteArray(Charsets.UTF_8).let {
            if (it.size > 255) it.copyOf(255) else it
        }
        byteArrayOf(0x01, nameBytes.size.toByte()) + nameBytes + byteArrayOf(0x00)
    }

    companion object {
        fun create(
            name: String,
            destination: PacketDestination = PacketDestination.DEVICE
        ): RenamePacket {
            return RenamePacket(
                name = name,
                destination = destination,
            )
        }
    }
}
