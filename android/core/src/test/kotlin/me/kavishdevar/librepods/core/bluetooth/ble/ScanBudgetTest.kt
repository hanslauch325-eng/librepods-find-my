package me.kavishdevar.librepods.core.bluetooth.ble

import org.junit.Assert.*
import org.junit.Test

class ScanBudgetTest {
    @Test fun cycleHonorsOffAndRequiresTwoAllowedModes() {
        for (raw in 0..255) {
            val mask = me.kavishdevar.librepods.core.devices.normalizedListeningCycle(raw, false)
            assertEquals(0, mask and 0xF1)
            assertTrue(Integer.bitCount(mask) >= 2)
        }
        assertEquals(6, me.kavishdevar.librepods.core.devices.normalizedListeningCycle(7, false))
        assertEquals(3, me.kavishdevar.librepods.core.devices.normalizedListeningCycle(3, true))
    }

    @Test fun proximityCanFollowAnotherContinuityMessage() {
        val frame = ByteArray(27).apply { this[0] = 7; this[1] = 25; this[2] = 1 }
        val prefix = byteArrayOf(16, 2, 4, 5)
        assertArrayEquals(frame, proximityFrame(prefix + frame))
        assertNull(proximityFrame(prefix + frame.copyOf(26)))
        assertNull(proximityFrame(byteArrayOf(16, 31) + frame))
        assertNull(proximityFrame(byteArrayOf(7, 17, 6) + ByteArray(16)))
    }

    @Test fun startsExpireIndividually() {
        val window = ScanWindow()
        repeat(5) { assertEquals(0L, window.reserve(it * 100L)) }
        assertEquals(29_750L, window.reserve(500L))
        assertEquals(1L, window.reserve(30_249L))
        assertEquals(0L, window.reserve(30_250L))
        assertEquals(100L, window.reserve(30_250L))
    }

    @Test fun rejectShortCaseAndTruncatedFrames() {
        val frame = ByteArray(27).apply { this[0] = 7; this[1] = 25; this[2] = 1 }
        for (size in 0..26) assertNull(budsFrameEnd(frame.copyOf(size)))
        assertEquals(27, budsFrameEnd(frame))
        frame[1] = 26
        assertNull(budsFrameEnd(frame))
        frame[1] = 25
        frame[2] = 6
        assertNull(budsFrameEnd(frame))
    }

    @Test fun deliveryDelayHasMargin() {
        assertEquals(5_000L, scanFreshnessMs(Long.MIN_VALUE))
        assertEquals(5_000L, scanFreshnessMs(0))
        assertEquals(12_500L, scanFreshnessMs(5_000))
    }
}
