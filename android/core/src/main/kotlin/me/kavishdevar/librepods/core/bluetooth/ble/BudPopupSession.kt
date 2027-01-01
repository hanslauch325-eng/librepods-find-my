package me.kavishdevar.librepods.core.bluetooth.ble

/** One session per pair. All times use elapsedRealtime, including batched BLE timestamps. */
class BudPopupSession {
    private var lastPacket = 0L
    private var lastOpenedAt = 0L
    private var interrupted = true
    private var dismissed = false

    fun inEar(packet: Long) {
        lastPacket = maxOf(lastPacket, packet)
        interrupted = true
        dismissed = false
        lastOpenedAt = 0L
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

    // Only the first fresh packet opens the card. A manual dismissal lasts until >7.5s without signal or in-ear.
    fun receive(packet: Long, now: Long): Boolean {
        if (packet <= lastPacket || now - packet !in 0L until TIMEOUT_MS) return false
        val gap = if (lastPacket > 0L) packet - lastPacket else Long.MAX_VALUE
        val expired = lastPacket > 0L && gap >= TIMEOUT_MS
        val inCooldown = lastOpenedAt > 0L && (now - lastOpenedAt) in 0L until MIN_REOPEN_COOLDOWN_MS && !expired
        val open = if (dismissed) {
            if (expired) {
                dismissed = false
                true
            } else {
                false
            }
        } else if (inCooldown) {
            false
        } else {
            interrupted || expired
        }
        lastPacket = packet
        interrupted = false
        if (open) {
            lastOpenedAt = now
        }
        return open
    }

    fun remaining(now: Long): Long =
        if (interrupted || dismissed) 0L else (TIMEOUT_MS - (now - lastPacket)).coerceAtLeast(0L)

    private companion object {
        const val TIMEOUT_MS = 7_500L
        const val MIN_REOPEN_COOLDOWN_MS = 10_000L
    }
}
