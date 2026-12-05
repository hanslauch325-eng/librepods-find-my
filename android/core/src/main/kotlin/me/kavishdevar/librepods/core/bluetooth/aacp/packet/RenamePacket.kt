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
     * Nutzlast: `01 <Länge in Bytes> <UTF-8-Name> 00`.
     *
     * Wichtig: Die Länge bezog sich vorher auf `name.length` – also auf die Anzahl der
     * **Zeichen**. Gesendet wird aber `name.toByteArray()` (UTF-8). Bei Umlauten, Akzenten
     * oder Emoji weichen beide Werte voneinander ab, die AirPods lesen dann eine falsche
     * Länge und verwerfen die Verbindung.
     *
     * Zusätzlich auf 255 Byte begrenzt: ein `toByte()` auf einen größeren Wert würde
     * negativ werden und den Rahmen zerstören.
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
