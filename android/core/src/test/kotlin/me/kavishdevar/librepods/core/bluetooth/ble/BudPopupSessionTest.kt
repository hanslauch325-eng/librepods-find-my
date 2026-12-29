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
}
