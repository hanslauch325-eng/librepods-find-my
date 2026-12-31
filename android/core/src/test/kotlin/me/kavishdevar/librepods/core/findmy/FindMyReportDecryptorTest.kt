/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * The 88-/89-byte layout is where an off-by-one silently produces wrong coordinates instead
 * of failing cleanly: the extra byte sits **after the timestamp**, not before it. These tests
 * construct both variants and verify round-trip decryption.
 */
class FindMyReportDecryptorTest {

    private val privateKeyD = ByteArray(28).also { SecureRandom().nextBytes(it) }

    private val latitude = 52.520008
    private val longitude = 13.404954
    private val accuracy = 12
    private val confidence = 3
    private val status = 0x40
    private val publishedAt = 1_766_000_000_000L

    @Test
    fun readsTheEightyEightByteLayout() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = false
        )
        assertEquals(88, payload.size)

        val report = FindMyReportDecryptor.decrypt(privateKeyD, payload)
        assertNotNull("88-byte report must be readable", report)
        assertEquals(latitude, report!!.latitude, 1e-6)
        assertEquals(longitude, report.longitude, 1e-6)
        assertEquals(accuracy, report.horizontalAccuracyMeters)
        assertEquals(confidence, report.confidence)
        assertEquals(publishedAt, report.publishedAtEpochMs)
        assertTrue("88-byte variant must not be marked extended", !report.extended)
    }

    @Test
    fun readsTheEightyNineByteLayoutWithTheExtraByteBehindTheTimestamp() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = true
        )
        assertEquals(89, payload.size)

        val report = FindMyReportDecryptor.decrypt(privateKeyD, payload)
        assertNotNull("89-byte report must be readable", report)
        assertEquals(latitude, report!!.latitude, 1e-6)
        assertEquals(longitude, report.longitude, 1e-6)
        assertEquals(accuracy, report.horizontalAccuracyMeters)
        assertEquals("confidence byte shifts by one in 89-byte layout", confidence, report.confidence)
        assertEquals("status byte of extended variant", status, report.status.toInt() and 0xFF)
        assertEquals(publishedAt, report.publishedAtEpochMs)
        assertTrue(report.extended)
    }

    /**
     * **Regression test for the double-counter bug.**
     *
     * Builds the report directly with the reference formula (`sha256(shared ‖ 00000001 ‖ ephPub)`),
     * **without** `BeaconRatchet.kdf`. Previously both the test helper and decryptor had the same
     * bug — including the counter twice — so tests stayed green while every real report failed the
     * GCM tag.
     */
    @Test
    fun decryptsTheReferenceFormat() {
        val ephPub = BeaconRatchet.pointForScalar(FindMyReportDecryptor.randomScalar())
        val shared = BeaconRatchet.sharedSecretX(privateKeyD, ephPub)
        assertNotNull("test point must lie on the curve", shared)

        val symmetric = java.security.MessageDigest.getInstance("SHA-256").digest(
            shared!! + byteArrayOf(0, 0, 0, 1) + ephPub
        )
        val aesKey = symmetric.copyOfRange(0, 16)
        val iv = symmetric.copyOfRange(16, 32)

        val plain = ByteArray(10)
        val latRaw = (52.520008 * 10_000_000.0).toLong().toInt()
        val lonRaw = (13.404954 * 10_000_000.0).toLong().toInt()
        plain[0] = (latRaw ushr 24).toByte(); plain[1] = (latRaw ushr 16).toByte()
        plain[2] = (latRaw ushr 8).toByte(); plain[3] = latRaw.toByte()
        plain[4] = (lonRaw ushr 24).toByte(); plain[5] = (lonRaw ushr 16).toByte()
        plain[6] = (lonRaw ushr 8).toByte(); plain[7] = lonRaw.toByte()
        plain[8] = 12
        plain[9] = 0

        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(aesKey, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(ByteArray(0))
        val sealed = cipher.doFinal(plain)

        val appleSeconds = 1_766_000_000L - 978_307_200L
        val payload = ByteArray(88)
        payload[0] = (appleSeconds ushr 24).toByte(); payload[1] = (appleSeconds ushr 16).toByte()
        payload[2] = (appleSeconds ushr 8).toByte(); payload[3] = appleSeconds.toByte()
        payload[4] = 8                                    // confidence
        ephPub.copyInto(payload, 5)                       // 57 bytes, starts with 0x04
        sealed.copyOfRange(0, 10).copyInto(payload, 62)
        sealed.copyOfRange(10, 26).copyInto(payload, 72)

        val report = FindMyReportDecryptor.decrypt(privateKeyD, payload)
        assertNotNull("report in reference format must be readable", report)
        assertEquals(52.520008, report!!.latitude, 1e-6)
        assertEquals(13.404954, report.longitude, 1e-6)
        assertEquals(8, report.confidence)
        assertEquals(1_766_000_000_000L, report.publishedAtEpochMs)
    }

    @Test
    fun rejectsAReportThatBelongsToAnotherWindow() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = false
        )
        val otherKey = ByteArray(28).also { SecureRandom().nextBytes(it) }

        assertNull(
            "a foreign key must not decrypt the report",
            FindMyReportDecryptor.decrypt(otherKey, payload)
        )
    }

    @Test
    fun rejectsTruncatedOrMalformedPayloads() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = false
        )

        assertNull(FindMyReportDecryptor.decrypt(privateKeyD, payload.copyOfRange(0, 40)))

        // Invalid point prefix at the expected offset.
        val broken = payload.copyOf()
        broken[5] = 0x02
        assertNull(FindMyReportDecryptor.decrypt(privateKeyD, broken))
    }

    @Test
    fun handlesALeadingZeroInTheSharedSecret() {
        // A key whose ECDH X coordinate starts with a zero byte: `BigInteger` strips leading
        // zeros, so without zero-padding to 28 bytes the KDF input no longer matches.
        repeat(48) { attempt ->
            val candidate = ByteArray(28).also { SecureRandom().nextBytes(it) }
            val payload = FindMyReportDecryptor.buildForTest(
                candidate, latitude, longitude, accuracy, status, confidence, publishedAt,
                extended = attempt % 2 == 0
            )
            val report = FindMyReportDecryptor.decrypt(candidate, payload)
            assertNotNull("attempt $attempt must be readable", report)
            assertEquals(latitude, report!!.latitude, 1e-6)
        }
    }
}
