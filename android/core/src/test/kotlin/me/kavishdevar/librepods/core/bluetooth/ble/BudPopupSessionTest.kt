package me.kavishdevar.librepods.core.bluetooth.ble

import org.junit.Assert.*
import org.junit.Test

class BudPopupSessionTest {
    @Test fun eitherBudRefreshesSameSession() {
        val session = BudPopupSession()
        assertTrue(session.receive(100, 100))
        assertFalse(session.receive(2800, 2900))
        assertEquals(1L, session.remaining(5799))
        assertEquals(0L, session.remaining(5800))
        assertTrue(session.receive(5800, 5800))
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
        assertFalse(session.receive(100, 3100))
        assertTrue(session.receive(4000, 4050))
        assertFalse(session.receive(3990, 4100))
        assertEquals(2900L, session.remaining(4100))
    }

    @Test fun manualDismissBlocksUntilMoreThanThreeSecondsWithoutSignal() {
        val session = BudPopupSession()
        assertTrue(session.receive(1_000, 1_000))
        session.dismiss()
        assertTrue(session.isDismissed(1_500))
        assertEquals(0L, session.remaining(1_500))
        // Continuous packets while lid stays open must not reopen
        assertFalse(session.receive(2_500, 2_500))
        assertFalse(session.receive(5_500, 5_500)) // exactly 3000ms is not > 3s
        assertTrue(session.isDismissed(6_000))
        // Gap > 3s means lid was closed; next fresh packet reopens
        assertFalse(session.isDismissed(8_501))
        assertTrue(session.receive(8_501, 8_501))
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
