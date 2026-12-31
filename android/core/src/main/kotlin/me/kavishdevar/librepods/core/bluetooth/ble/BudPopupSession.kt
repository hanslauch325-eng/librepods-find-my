package me.kavishdevar.librepods.core.bluetooth.ble

/** One session per pair. All times use elapsedRealtime, including batched BLE timestamps. */
class BudPopupSession {
    private var lastPacket = 0L
    private var interrupted = true
    private var dismissed = false

    fun inEar(packet: Long) {
        lastPacket = maxOf(lastPacket, packet)
        interrupted = true
        dismissed = false
    }

    /**
     * Marks the current open-lid session as manually dismissed by the user (e.g. tapping Done).
     * Further BLE packets from the same session will not reopen the popup until either no bud
     * BLE signal is seen for more than [TIMEOUT_MS] (lid closed) or an ear-insertion occurs.
     */
    fun dismiss() {
        dismissed = true
    }

    fun isDismissed(now: Long): Boolean {
        if (!dismissed) return false
        if (lastPacket > 0L && now - lastPacket > TIMEOUT_MS) {
            dismissed = false
            return false
        }
        return true
    }

    // Only the first fresh packet opens the card. A manual dismissal lasts until >3s without signal or in-ear.
    fun receive(packet: Long, now: Long): Boolean {
        if (packet <= lastPacket || now - packet !in 0L until TIMEOUT_MS) return false
        val expired = lastPacket > 0L && packet - lastPacket >= TIMEOUT_MS
        val open = if (dismissed) {
            if (packet - lastPacket > TIMEOUT_MS) {
                dismissed = false
                true
            } else {
                false
            }
        } else {
            interrupted || expired
        }
        lastPacket = packet
        interrupted = false
        return open
    }

    fun remaining(now: Long): Long =
        if (interrupted || dismissed) 0L else (TIMEOUT_MS - (now - lastPacket)).coerceAtLeast(0L)

    private companion object {
        const val TIMEOUT_MS = 3_000L
    }
}
