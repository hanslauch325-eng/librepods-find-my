package me.kavishdevar.librepods.core.bluetooth.ble

/** One session per pair. All times use elapsedRealtime, including batched BLE timestamps. */
class BudPopupSession {
    private var lastPacket = 0L
    private var interrupted = true

    fun inEar(packet: Long) {
        lastPacket = maxOf(lastPacket, packet)
        interrupted = true
    }

    // Only the first fresh packet opens the card. A manual dismissal lasts until a new session.
    fun receive(packet: Long, now: Long): Boolean {
        if (packet <= lastPacket || now - packet !in 0L until TIMEOUT_MS) return false
        val open = interrupted || packet - lastPacket >= TIMEOUT_MS
        lastPacket = packet
        interrupted = false
        return open
    }

    fun remaining(now: Long): Long =
        if (interrupted) 0L else (TIMEOUT_MS - (now - lastPacket)).coerceAtLeast(0L)

    private companion object {
        const val TIMEOUT_MS = 3_000L
    }
}
