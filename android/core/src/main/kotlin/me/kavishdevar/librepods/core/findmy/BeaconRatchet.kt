/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Der Key-Ratchet eines Find-My-Trackers.
 *
 * Ein Tracker sendet alle ~15 Minuten einen anderen öffentlichen Schlüssel `Pᵢ`, damit
 * Fremdgeräte ihn nicht über die Zeit verketten können. Der Besitzer leitet alle `Pᵢ`
 * deterministisch aus dem Master-Beacon-Key `(d₀, SK₀)` ab — deshalb braucht man für den
 * Abruf keine Verbindung zum Gerät, sondern nur diese beiden Werte.
 *
 * ```text
 * SKᵢ = X9.63-KDF(SKᵢ₋₁, "update")                     32 Byte
 * uᵢ,vᵢ = X9.63-KDF(SKᵢ, "diversify")                  72 Byte, je 36
 * dᵢ  = (uᵢ·d₀ + vᵢ) mod n                             P-224
 * Pᵢ  = dᵢ · G
 * id  = SHA256(Pᵢ.X ‖ Pᵢ.Y)                           56 Byte ohne 04-Präfix
 * ```
 *
 * Der letzte Schritt ist der wichtige: der Hash läuft über den **unkomprimierten** Punkt.
 * Aus dem 28-Byte-Beacon auf der Luft lässt er sich nicht bilden, der volle Punkt ist nötig.
 * Deshalb beginnt alles bei `d₀`/`SK₀` und nicht beim empfangenen Beacon.
 */
object BeaconRatchet {

    private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF000000000000000000000001", 16)
    private val A = P.subtract(BigInteger.valueOf(3))
    private val B = BigInteger("B4050A850C04B3ABF54132565044B0B7D7BFD8BA270B39432355FFB4", 16)
    private val GX = BigInteger("B70E0CBD6BB4BF7F321390B94A03C1D356C21122343280D6115C1D21", 16)
    private val GY = BigInteger("BD376388B5F723FB4C22DFE6CD4375A05A07476444D5819985007E34", 16)
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFF16A2E0B8F03E13DD29455C5C2A3D", 16)

    private const val COORD_BYTES = 28

    init {
        check(isOnCurve(GX to GY)) { "NIST-P-224-Generator liegt nicht auf der Kurve" }
    }

    /**
     * Ein rotierter Schlüssel samt seinem Such-Hash.
     *
     * @param index Zeitfenster seit dem Enrollment. 0 = der bei der Provisionierung
     *   erzeugte Schlüssel, jeder Schritt entspricht 15 Minuten.
     */
    data class DerivedKey(
        val index: Int,
        val privateKeyD: ByteArray,
        val idHash: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DerivedKey) return false
            return index == other.index && idHash.contentEquals(other.idHash)
        }

        override fun hashCode(): Int = 31 * index + idHash.contentHashCode()
    }

    /**
     * Leitet die Schlüssel für die Zeitfenster `fromIndex..toIndex` ab.
     *
     * Beginnt bewusst bei Index 0 und rechnet vorwärts, weil jeder Schritt auf dem
     * vorherigen aufbaut — ein Direktsprung ist nicht möglich.
     */
    fun deriveRange(
        material: BeaconKeyMaterial,
        fromIndex: Int,
        toIndex: Int
    ): List<DerivedKey> {
        require(fromIndex >= 0) { "fromIndex darf nicht negativ sein" }
        require(toIndex >= fromIndex) { "toIndex muss >= fromIndex sein" }
        require(material.privateKey.size == COORD_BYTES) {
            "P-224-Privatschlüssel muss $COORD_BYTES Byte lang sein"
        }
        require(material.sharedSecret.size == 32) {
            "SK0 muss 32 Byte lang sein"
        }

        val d0 = BigInteger(1, material.privateKey)
        require(d0 > BigInteger.ZERO && d0 < N) {
            "P-224-Privatschlüssel muss im Bereich 1..n-1 liegen"
        }
        var sk = material.shaSK
        var index = 0
        val out = mutableListOf<DerivedKey>()

        while (index <= toIndex) {
            if (index >= fromIndex) {
                val diversify = kdf(sk, "diversify", 72)
                val u = BigInteger(1, diversify.copyOfRange(0, 36))
                val v = BigInteger(1, diversify.copyOfRange(36, 72))
                val di = u.multiply(d0).add(v).mod(N)
                require(di != BigInteger.ZERO) { "Rotierter P-224-Schlüssel ist ungültig (dᵢ=0)" }

                val point = multiply(di, GX to GY)
                val x = toFixed(point.first)
                val y = toFixed(point.second)
                val hash = MessageDigest.getInstance("SHA-256")
                    .digest(x + y)

                out += DerivedKey(index, toFixed(di), hash)
            }

            // Ein Fenster weiter: SKᵢ = KDF(SKᵢ₋₁, "update")
            sk = kdf(sk, "update", 32)
            index++
        }
        return out
    }

    /** Bequemer Zugriff auf den Startwert, damit der Aufrufer die Byte-Arrays nicht kennt. */
    private val BeaconKeyMaterial.shaSK: ByteArray get() = sharedSecret

    /**
     * ANSI X9.63 KDF.
     *
     * `KDF(Z, SharedInfo) = SHA256(Z ‖ counter(1)) ‖ SHA256(Z ‖ counter(2)) ‖ …`
     * mit 4-Byte-Big-Endian-Zähler ab 1.
     */
    internal fun kdf(z: ByteArray, sharedInfo: String, length: Int): ByteArray {
        val info = sharedInfo.toByteArray(Charsets.US_ASCII)
        val digest = MessageDigest.getInstance("SHA-256")
        val out = ByteArray(length)
        var written = 0
        var counter = 1
        while (written < length) {
            digest.reset()
            digest.update(z)
            digest.update(
                byteArrayOf(
                    (counter ushr 24).toByte(),
                    (counter ushr 16).toByte(),
                    (counter ushr 8).toByte(),
                    counter.toByte()
                )
            )
            digest.update(info)
            val block = digest.digest()
            val take = minOf(block.size, length - written)
            block.copyInto(out, written, 0, take)
            written += take
            counter++
        }
        return out
    }

    private fun isOnCurve(point: Pair<BigInteger, BigInteger>): Boolean {
        val (x, y) = point
        val left = y.pow(2).mod(P)
        val right = x.pow(3).add(A.multiply(x)).add(B).mod(P)
        return left == right
    }

    /** Skalarmultiplikation `k·G` über Double-and-Add in affinen Koordinaten. */
    private fun multiply(
        k: BigInteger,
        point: Pair<BigInteger, BigInteger>
    ): Pair<BigInteger, BigInteger> {
        var result: Pair<BigInteger, BigInteger>? = null
        var addend: Pair<BigInteger, BigInteger>? = point
        var e = k.mod(N)
        while (e > BigInteger.ZERO) {
            if (e.testBit(0)) {
                result = add(result, addend!!)
            }
            addend = double(addend!!)
            e = e.shiftRight(1)
        }
        return result ?: throw IllegalStateException("Punkt im Unendlichen")
    }

    private fun add(
        p: Pair<BigInteger, BigInteger>?,
        q: Pair<BigInteger, BigInteger>
    ): Pair<BigInteger, BigInteger> {
        if (p == null) return q
        val (x1, y1) = p
        val (x2, y2) = q
        if (x1 == x2) {
            if (y1 != y2 || y1 == BigInteger.ZERO) throw IllegalStateException("Punkt im Unendlichen")
            return double(p)
        }
        val lambda = y2.subtract(y1).multiply(x2.subtract(x1).modInverse(P)).mod(P)
        val x3 = lambda.pow(2).subtract(x1).subtract(x2).mod(P)
        val y3 = lambda.multiply(x1.subtract(x3)).subtract(y1).mod(P)
        return x3 to y3
    }

    private fun double(p: Pair<BigInteger, BigInteger>): Pair<BigInteger, BigInteger> {
        val (x, y) = p
        if (y == BigInteger.ZERO) throw IllegalStateException("Punkt im Unendlichen")
        val lambda = x.pow(2).multiply(BigInteger.valueOf(3)).add(A)
            .multiply(y.shiftLeft(1).modInverse(P)).mod(P)
        val x3 = lambda.pow(2).subtract(x.shiftLeft(1)).mod(P)
        val y3 = lambda.multiply(x.subtract(x3)).subtract(y).mod(P)
        return x3 to y3
    }

    /** Feste 28-Byte-Darstellung, links mit Nullen aufgefüllt. */
    private fun toFixed(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == COORD_BYTES -> raw
            raw.size > COORD_BYTES -> raw.copyOfRange(raw.size - COORD_BYTES, raw.size)
            else -> ByteArray(COORD_BYTES - raw.size) + raw
        }
    }
}
