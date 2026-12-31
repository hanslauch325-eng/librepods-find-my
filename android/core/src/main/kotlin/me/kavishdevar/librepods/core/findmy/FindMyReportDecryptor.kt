/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Decrypts a `LocationReport` from `acsnservice/fetch`.
 *
 * **Structure.** A report is a third-party Apple device's sighting of a beacon: an ephemeral
 * P-224 public key so the shared X coordinate can be computed, plus the coordinates themselves
 * encrypted with an AES key derived from it. Only the owner can read it because only they know
 * `dᵢ` — the private key of the exact 15-minute (primary) or 24-hour (secondary) window in
 * which the report was created.
 *
 * **Two lengths, one layout.** Reports come in 88-byte and 89-byte variants. The extra byte
 * sits **after the 4-byte timestamp at index 4**, not at the beginning:
 *
 * ```text
 * 88 bytes: [0..3] ts  [4] confidence  [5..61] ephPub(57)  [62..71] encData(10)  [72..87] tag(16)
 * 89 bytes: [0..3] ts  [4] status      [5] confidence  [6..62] ephPub  [63..72] encData  [73..88] tag
 * ```
 *
 * Therefore, when the length exceeds 88 bytes, **byte 4 is removed** and we verify that the
 * ephemeral public key prefix `0x04` (uncompressed point) sits at the expected offset. Simply
 * trimming from the front shifts everything by one and only fails at the GCM tag — where the
 * error message gives no clue about the root cause.
 */
object FindMyReportDecryptor {

    /** Difference between the Apple epoch (2001-01-01) and the Unix epoch, in seconds. */
    private const val APPLE_EPOCH_OFFSET_SECONDS = 978_307_200L

    /** `dᵢ` is a P-224 scalar: 28 bytes. */
    private const val PRIVATE_KEY_BYTES = 28

    private const val TIMESTAMP_BYTES = 4
    private const val PUBLIC_KEY_BYTES = 57
    private const val ENCRYPTED_BYTES = 10
    private const val TAG_BYTES = 16
    private const val PLAIN_BYTES = 10

    /** A decrypted location report. */
    data class DecryptedReport(
        val latitude: Double,
        val longitude: Double,
        val horizontalAccuracyMeters: Int,
        val confidence: Int,
        /** Status/flag byte from the 89-byte variant, or 0 otherwise. */
        val status: Byte,
        val publishedAtEpochMs: Long,
        /** Whether the report used the 89-byte variant — for log diagnostics. */
        val extended: Boolean
    )

    /**
     * @param privateKeyD `dᵢ` for the time window, 28 bytes
     * @param payload the raw report bytes from `results[].payload`
     * @return `null` if the report does not match this key or is malformed
     */
    fun decrypt(privateKeyD: ByteArray, payload: ByteArray): DecryptedReport? {
        if (privateKeyD.size != PRIVATE_KEY_BYTES) return null

        val extended = payload.size > 88
        val data = if (extended) {
            // Byte 4 is the extra status byte — everything after it keeps the same layout.
            ByteArray(payload.size - 1).also {
                payload.copyInto(it, 0, 0, 4)
                payload.copyInto(it, 4, 5, payload.size)
            }
        } else {
            payload
        }

        if (data.size != TIMESTAMP_BYTES + 1 + PUBLIC_KEY_BYTES + ENCRYPTED_BYTES + TAG_BYTES) {
            return null
        }

        val confidence = data[TIMESTAMP_BYTES].toInt() and 0xFF
        val ephemeral = data.copyOfRange(TIMESTAMP_BYTES + 1, TIMESTAMP_BYTES + 1 + PUBLIC_KEY_BYTES)
        if (ephemeral[0] != 0x04.toByte()) return null

        val encryptedStart = TIMESTAMP_BYTES + 1 + PUBLIC_KEY_BYTES
        val encrypted = data.copyOfRange(encryptedStart, encryptedStart + ENCRYPTED_BYTES)
        val tag = data.copyOfRange(encryptedStart + ENCRYPTED_BYTES, data.size)

        val plain = try {
            decryptAes(privateKeyD, ephemeral, encrypted, tag)
        } catch (t: Throwable) {
            // A mismatched key fails the GCM tag check — normal when the report belongs to a
            // different time window, not an error worth reporting.
            return null
        }
        if (plain.size != PLAIN_BYTES) return null

        val latitude = readInt(plain, 0) / 10_000_000.0
        val longitude = readInt(plain, 4) / 10_000_000.0
        val accuracy = plain[8].toInt() and 0xFF
        val status = plain[9]

        val appleSeconds = readInt(data, 0).toLong() and 0xFFFFFFFFL
        return DecryptedReport(
            latitude = latitude,
            longitude = longitude,
            horizontalAccuracyMeters = accuracy,
            confidence = confidence,
            status = status,
            publishedAtEpochMs = (appleSeconds + APPLE_EPOCH_OFFSET_SECONDS) * 1000L,
            extended = extended
        )
    }

    private fun decryptAes(
        privateKeyD: ByteArray,
        ephemeralPublic: ByteArray,
        encrypted: ByteArray,
        tag: ByteArray
    ): ByteArray {
        // ECDH via `BeaconRatchet`'s curve arithmetic: `secp224r1` is available on Android
        // but missing on some desktop JDKs, and tests must run on both.
        val shared = BeaconRatchet.sharedSecretX(privateKeyD, ephemeralPublic)
            ?: throw IllegalArgumentException("the ephemeral point is not on P-224")

        // **The counter comes from the KDF, not from SharedInfo.** The reference computes
        // `sha256(shared ‖ 00000001 ‖ ephPub)`; `BeaconRatchet.kdf` writes `00000001` itself.
        // Prepending another prefix produced `… ‖ 00000001 ‖ 00000001 ‖ ephPub`, causing every
        // real report to fail the GCM tag while self-built test reports kept passing (both
        // sides had the same bug).
        val derived = BeaconRatchet.kdf(shared, ephemeralPublic, 32)
        val aesKey = derived.copyOfRange(0, 16)
        val iv = derived.copyOfRange(16, 32)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(aesKey, "AES"),
            GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(ByteArray(0))
        cipher.update(encrypted)
        return cipher.doFinal(tag)
    }

    private fun normalise(value: ByteArray, size: Int): ByteArray =
        when {
            value.size == size -> value
            value.size > size -> value.copyOfRange(value.size - size, value.size)
            else -> ByteArray(size).also { value.copyInto(it, size - value.size) }
        }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    // ------------------------------------------------------------------------------------
    // Tests only: build a report that `decrypt` must be able to read back.
    // ------------------------------------------------------------------------------------

    /**
     * Builds a report for [privateKeyD] — for unit-testing the binary layout.
     *
     * Mirrors the inverse of [decrypt]: generate an ephemeral key pair, compute the shared X
     * coordinate, run the KDF, encrypt with AES-GCM, and assemble the fields. A test checking
     * only a hardcoded byte sequence would miss an off-by-one in the 89-byte layout; this
     * catches it while keeping both directions symmetric.
     */
    internal fun buildForTest(
        privateKeyD: ByteArray,
        latitude: Double,
        longitude: Double,
        accuracy: Int,
        status: Int,
        confidence: Int,
        publishedAtEpochMs: Long,
        extended: Boolean,
        ephemeralScalar: ByteArray = randomScalar()
    ): ByteArray {
        val encoded = BeaconRatchet.pointForScalar(ephemeralScalar)
        val shared = BeaconRatchet.sharedSecretX(privateKeyD, encoded)
            ?: throw IllegalArgumentException("the test key is not a valid P-224 scalar")
        // Same path as `decrypt`: counter from the KDF, ephPub as SharedInfo.
        val derived = BeaconRatchet.kdf(shared, encoded, 32)

        val plain = ByteArray(PLAIN_BYTES)
        writeInt(plain, 0, (latitude * 10_000_000.0).toLong().toInt())
        writeInt(plain, 4, (longitude * 10_000_000.0).toLong().toInt())
        plain[8] = accuracy.toByte()
        plain[9] = status.toByte()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(derived.copyOfRange(0, 16), "AES"),
            GCMParameterSpec(128, derived.copyOfRange(16, 32))
        )
        cipher.updateAAD(ByteArray(0))
        val sealed = cipher.doFinal(plain)               // 10 bytes + 16-byte tag
        val encrypted = sealed.copyOfRange(0, ENCRYPTED_BYTES)
        val tag = sealed.copyOfRange(ENCRYPTED_BYTES, sealed.size)

        val appleSeconds = (publishedAtEpochMs / 1000L - APPLE_EPOCH_OFFSET_SECONDS)
        val out = if (extended) {
            ByteArray(89).also {
                writeInt(it, 0, appleSeconds.toInt())
                it[4] = status.toByte()               // the extra byte after the timestamp
                it[5] = confidence.toByte()
                encoded.copyInto(it, 6)
                encrypted.copyInto(it, 63)
                tag.copyInto(it, 73)
            }
        } else {
            ByteArray(88).also {
                writeInt(it, 0, appleSeconds.toInt())
                it[4] = confidence.toByte()
                encoded.copyInto(it, 5)
                encrypted.copyInto(it, 62)
                tag.copyInto(it, 72)
            }
        }
        return out
    }

    /** A random scalar for the ephemeral point in tests. */
    internal fun randomScalar(): ByteArray =
        ByteArray(PRIVATE_KEY_BYTES).also { SecureRandom().nextBytes(it) }

    private fun writeInt(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

}
