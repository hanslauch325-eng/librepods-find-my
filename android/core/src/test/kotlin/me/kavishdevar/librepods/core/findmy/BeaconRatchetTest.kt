package me.kavishdevar.librepods.core.findmy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BeaconRatchetTest {

    @Test
    fun derivesTheSameWindowDeterministically() {
        val material = BeaconKeyMaterial(
            privateKey = ByteArray(28).also { it[27] = 1 },
            sharedSecret = ByteArray(32) { it.toByte() }
        )

        val first = BeaconRatchet.deriveRange(material, fromIndex = 0, toIndex = 2)
        val second = BeaconRatchet.deriveRange(material, fromIndex = 0, toIndex = 2)

        assertEquals(3, first.size)
        first.zip(second).forEach { (left, right) ->
            assertEquals(left.index, right.index)
            assertArrayEquals(left.privateKeyD, right.privateKeyD)
            assertArrayEquals(left.idHash, right.idHash)
        }
    }

    @Test
    fun rejectsWrongKeyMaterialLengths() {
        val invalidPrivate = BeaconKeyMaterial(ByteArray(27), ByteArray(32))
        val invalidSecret = BeaconKeyMaterial(ByteArray(28).also { it[27] = 1 }, ByteArray(31))

        assertFails { BeaconRatchet.deriveRange(invalidPrivate, 0, 0) }
        assertFails { BeaconRatchet.deriveRange(invalidSecret, 0, 0) }
    }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        throw AssertionError("Expected invalid key material to be rejected")
    }
}
