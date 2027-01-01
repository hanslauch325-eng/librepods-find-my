package me.kavishdevar.librepods.core.bluetooth.ble

import org.junit.Assert.*
import org.junit.Test

class BudPopupSessionTest {
    @Test fun eitherBudRefreshesSameSession() {
        val session = BudPopupSession()
        assertTrue(session.receive(100, 100))
        assertFalse(session.receive(4_000, 4_100))
        assertEquals(1L, session.remaining(11_499))
        assertEquals(0L, session.remaining(11_500))
        assertTrue(session.receive(11_500, 11_500))
    }

    @Test fun inEarRequiresANewSignal() {
        val session = BudPopupSession()
        assertTrue(session.receive(100, 100))
        session.inEar(200)
        assertEquals(0L, session.remaining(201))
        assertFalse(session.receive(200, 202))
        assertTrue(session.receive(203, 203))
    }

    @Test fun ignoresStaleAndOutOfOrderBatches() {
        val session = BudPopupSession()
        assertFalse(session.receive(100, 7_600))
        assertTrue(session.receive(8_000, 8_050))
        assertFalse(session.receive(7_990, 8_100))
        assertEquals(7_400L, session.remaining(8_100))
    }

    @Test fun manualDismissBlocksUntilFullBleSilence() {
        val session = BudPopupSession()
        assertTrue(session.receive(1_000, 1_000))
        session.dismiss()
        assertTrue(session.isDismissed(1_500))
        assertEquals(0L, session.remaining(1_500))
        // Continuous packets (including 3-5s crowded BLE gaps) while lid stays open must not reopen
        assertFalse(session.receive(4_500, 4_500))
        assertFalse(session.receive(9_000, 9_000))
        assertTrue(session.isDismissed(14_000))
        // Gap > 7.5s means lid was genuinely closed; next fresh packet reopens
        assertFalse(session.isDismissed(16_501))
        assertTrue(session.receive(16_501, 16_501))
    }

    @Test fun manualDismissClearedByInEar() {
        val session = BudPopupSession()
        assertTrue(session.receive(1_000, 1_000))
        session.dismiss()
        assertFalse(session.receive(2_000, 2_000))
        session.inEar(2_500)
        assertFalse(session.isDismissed(2_600))
        assertTrue(session.receive(2_700, 2_700))
    }
}
