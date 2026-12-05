/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

/**
 * Ein Standort, den Apples Netzwerk zu einem Beacon gemeldet hat.
 *
 * Das ist die Entschlüsselung eines `LocationReport` aus `acsnservice/fetch`. Es gibt
 * **keine** Live-Position: die Reports sind Momentaufnahmen, die ein fremdes Apple-Gerät
 * in der Nähe des Trackers hochgeladen hat. Zwischen Aufnahme und Abruf können Stunden
 * liegen, und die Zahl der Reports hängt davon ab, wie viele Fremdgeräte vorbeikamen.
 *
 * @param confidence Wie viele Fremdgeräte den Beacon im selben Zeitfenster gesehen haben.
 *   Erst ab 2 ist ein Report brauchbar; bei 1 ist der Punkt reines Rauschen.
 */
data class SeekPoint(
    val latitude: Double,
    val longitude: Double,
    val horizontalAccuracyMeters: Double,
    val confidence: Int,
    val publishedAtEpochMs: Long,
    val sourceDescription: String = "Apple Find My"
)

/**
 * Der Schlüsselsatz, mit dem sich die Advertisement-Beacons eines Trackers entschlüsseln
 * lassen.
 *
 * Ein Tracker sendet alle ~15 Minuten einen anderen öffentlichen Schlüssel `Pᵢ`, abgeleitet
 * aus dem Master-Beacon-Key `(d₀, SK₀)`. Ohne `d₀` lässt sich aus einem empfangenen
 * `LocationReport` nichts rekonstruieren — die Koordinaten sind mit dem Shared Secret
 * verschlüsselt, das nur der Besitzer kennt.
 *
 * Deshalb ist [BeaconKeySource] der einzige Engpass des ganzen Features: die Karte selbst
 * ist trivial, die Schlüssel sind es nicht.
 */
data class BeaconKeyMaterial(
    /** Privater P-224-Schlüssel `d₀`, 28 Byte. */
    val privateKey: ByteArray,
    /** Symmetrischer Master-Key `SK₀`, 32 Byte. */
    val sharedSecret: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BeaconKeyMaterial) return false
        return privateKey.contentEquals(other.privateKey) &&
            sharedSecret.contentEquals(other.sharedSecret)
    }

    override fun hashCode(): Int =
        31 * privateKey.contentHashCode() + sharedSecret.contentHashCode()
}

/**
 * Woher die Schlüssel kommen.
 *
 * Zwei Implementierungen sind vorgesehen:
 *
 * 1. [CloudKitBeaconKeySource] — liest den `BeaconStore` der angemeldeten Apple-ID über
 *    CloudKit. Das ist der einzige Weg, der ohne Reverse-Engineering der Enrollment-Opcodes
 *    funktioniert, weil die Schlüssel dort bereits liegen: das iPhone hat sie beim
 *    Erst-Pairing erzeugt und in der iCloud-Keychain abgelegt.
 *
 * 2. [SelfProvisionedBeaconKeySource] — eigene Schlüssel, die per BLE auf die AirPods
 *    geschrieben wurden. Blockiert, solange der `4a`-Block nicht vollständig bekannt ist
 *    (dort stecken ~270 Byte Material, deren Aufbau wir nicht kennen).
 */
interface BeaconKeySource {
    /** `true`, wenn diese Quelle aktuell Schlüssel liefern kann. */
    suspend fun isAvailable(): Boolean

    /**
     * Liefert die Schlüssel für den Tracker mit [deviceId] — oder eine leere Liste, wenn
     * die Quelle nichts hat. Eine leere Liste ist **kein** Fehler: ohne angemeldete
     * Apple-ID ist das der Normalfall.
     */
    suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial>
}

/**
 * Platzhalter für den CloudKit-Pfad.
 *
 * Nicht implementiert, und das ist Absicht: der Abruf braucht eine Anisette-gestützte
 * Anmeldung, die Apple seit Oktober 2026 nur noch für Client-Strings akzeptiert, die zur
 * Plattform der Anisette-Machine-ID passen. Ein Android-Client-String wird abgewiesen.
 * Ohne diese Anmeldung gibt es kein `searchPartyToken` und damit keinen Abruf.
 */
class CloudKitBeaconKeySource : BeaconKeySource {
    override suspend fun isAvailable(): Boolean = false

    override suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial> = emptyList()
}

/**
 * Platzhalter für selbst provisionierte Schlüssel.
 *
 * Würde funktionieren, sobald der `4a`-Block vollständig nachgebaut werden kann. Bis dahin
 * liefert die Quelle nichts — sie ist der Ort, an dem der BLE-Pfad später andockt, ohne
 * dass die Karte selbst angefasst werden muss.
 */
class SelfProvisionedBeaconKeySource : BeaconKeySource {
    override suspend fun isAvailable(): Boolean = false

    override suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial> = emptyList()
}
