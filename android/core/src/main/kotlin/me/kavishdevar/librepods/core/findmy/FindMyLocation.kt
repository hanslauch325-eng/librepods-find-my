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
 * A location reported by Apple's network for a beacon.
 *
 * This is the decrypted result of a `LocationReport` from `acsnservice/fetch`. There is
 * **no** live position: reports are snapshots uploaded by a nearby third-party Apple device.
 * Hours can pass between sighting and retrieval, and the number of reports depends on how
 * many third-party devices passed by.
 *
 * @param confidence How many third-party devices observed the beacon in the same time window.
 *   Reports are only usable starting at 2; at 1 the point is effectively noise.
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
 * The key set used to decrypt a tracker's advertisement beacons.
 *
 * A tracker broadcasts a different public key `Pᵢ` every ~15 minutes, derived from the
 * master beacon key `(d₀, SK₀)`. Without `d₀`, nothing can be reconstructed from a received
 * `LocationReport` — the coordinates are encrypted with the shared secret known only to
 * the owner.
 *
 * That makes [BeaconKeySource] the single bottleneck of the entire feature: the map itself
 * is trivial, the keys are not.
 */
data class BeaconKeyMaterial(
    /** Private P-224 key `d₀`, 28 bytes. */
    val privateKey: ByteArray,
    /** Symmetric master key `SK₀`, 32 bytes. */
    val sharedSecret: ByteArray,
    /**
     * Additional 24-hour ratchet (`secondarySharedSecret`), 32 bytes, optional.
     *
     * In separated mode, Apple devices alternate between the primary (15-minute) and
     * secondary (24-hour) keys depending on separation duration. Without this path, a live
     * beacon may fail to match despite valid cryptography.
     */
    val secondarySharedSecret: ByteArray? = null,

    /** Enrollment timestamp; anchor for computing the current time window. */
    val pairingDateEpochMs: Long? = null,

    /** Optional alignment timestamp from the export (`KeyAlignmentRecord`). */
    val alignmentDateEpochMs: Long? = null,

    /** Optional accessory product identifier from the BeaconStore export. */
    val productId: Int? = null,

    /** Optional non-secret accessory metadata from the BeaconStore export. */
    val name: String? = null,
    val label: String? = null,
    val model: String? = null
) {
    /** Reference anchor for the ratchet: alignment date if present, otherwise pairing date. */
    val ratchetAnchorEpochMs: Long? get() = alignmentDateEpochMs ?: pairingDateEpochMs

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BeaconKeyMaterial) return false
        return privateKey.contentEquals(other.privateKey) &&
            sharedSecret.contentEquals(other.sharedSecret) &&
            (secondarySharedSecret?.contentEquals(other.secondarySharedSecret ?: ByteArray(0))
                ?: (other.secondarySharedSecret == null)) &&
            pairingDateEpochMs == other.pairingDateEpochMs &&
            alignmentDateEpochMs == other.alignmentDateEpochMs &&
            productId == other.productId &&
            name == other.name && label == other.label && model == other.model
    }

    override fun hashCode(): Int {
        var result = 31 * privateKey.contentHashCode() + sharedSecret.contentHashCode()
        result = 31 * result + (secondarySharedSecret?.contentHashCode() ?: 0)
        result = 31 * result + (pairingDateEpochMs?.hashCode() ?: 0)
        result = 31 * result + (alignmentDateEpochMs?.hashCode() ?: 0)
        result = 31 * result + (productId ?: 0)
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + (label?.hashCode() ?: 0)
        result = 31 * result + (model?.hashCode() ?: 0)
        return result
    }
}

/**
 * Source of beacon keys.
 *
 * Two implementations are planned:
 *
 * 1. [CloudKitBeaconKeySource] — reads the signed-in Apple ID's `BeaconStore` over CloudKit.
 *    This is the only path that works without reverse-engineering the enrollment opcodes,
 *    because the keys are already stored there: the iPhone generated them during initial
 *    pairing and saved them to iCloud Keychain.
 *
 * 2. [SelfProvisionedBeaconKeySource] — custom keys written to the AirPods over BLE.
 *    Blocked until the `4a` block is fully understood (it contains ~270 bytes of material
 *    whose format is still unknown).
 */
interface BeaconKeySource {
    /** `true` if this source can currently supply keys. */
    suspend fun isAvailable(): Boolean

    /**
     * Returns the keys for the tracker with [deviceId] — or an empty list if this source has
     * none. An empty list is **not** an error: without a signed-in Apple ID, that is expected.
     */
    suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial>
}

/**
 * Placeholder for the CloudKit path.
 *
 * Intentionally unimplemented: fetching requires an Anisette-backed login that, as of
 * October 2026, Apple only accepts for client strings matching the Anisette machine ID's
 * platform. An Android client string is rejected. Without that login there is no
 * `searchPartyToken` and therefore no fetch.
 */
class CloudKitBeaconKeySource : BeaconKeySource {
    override suspend fun isAvailable(): Boolean = false

    override suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial> = emptyList()
}

/**
 * Placeholder for self-provisioned keys.
 *
 * Will work once the `4a` block can be reconstructed completely. Until then this source
 * returns nothing — it serves as the attachment point for the BLE path later without
 * needing to modify the map UI.
 */
class SelfProvisionedBeaconKeySource : BeaconKeySource {
    override suspend fun isAvailable(): Boolean = false

    override suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial> = emptyList()
}
