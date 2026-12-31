package me.kavishdevar.librepods.xposed.findhub

import java.io.ByteArrayOutputStream

/**
 * Zero-dependency Protobuf wire encoder for synthesizing Google Find Hub's
 * `Device` (Lvqr), `DeviceIdentifier` (Lvqs), and `CleartextLocation` (Lvqi)
 * messages and parsing them through Find Hub's own `GeneratedMessageLite.parseFrom`.
 */
internal object FindHubProtoBuilder {

    private class WireWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarint(v: Long) {
            var value = v
            while ((value and 0x7FL.inv()) != 0L) {
                out.write(((value.toInt() and 0x7F) or 0x80))
                value = value ushr 7
            }
            out.write(value.toInt() and 0x7F)
        }

        fun writeTag(fieldNumber: Int, wireType: Int) {
            writeVarint(((fieldNumber shl 3) or wireType).toLong())
        }

        fun writeInt32(fieldNumber: Int, value: Int) {
            writeTag(fieldNumber, 0)
            writeVarint(value.toLong())
        }

        fun writeInt64(fieldNumber: Int, value: Long) {
            writeTag(fieldNumber, 0)
            writeVarint(value)
        }

        fun writeSFixed32(fieldNumber: Int, value: Int) {
            writeTag(fieldNumber, 5)
            out.write(value and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 24) and 0xFF)
        }

        fun writeBool(fieldNumber: Int, value: Boolean) {
            writeTag(fieldNumber, 0)
            writeVarint(if (value) 1L else 0L)
        }

        fun writeFloat(fieldNumber: Int, value: Float) {
            writeTag(fieldNumber, 5)
            val bits = java.lang.Float.floatToRawIntBits(value)
            out.write(bits and 0xFF)
            out.write((bits ushr 8) and 0xFF)
            out.write((bits ushr 16) and 0xFF)
            out.write((bits ushr 24) and 0xFF)
        }

        fun writeDouble(fieldNumber: Int, value: Double) {
            writeTag(fieldNumber, 1)
            val bits = java.lang.Double.doubleToRawLongBits(value)
            for (i in 0..7) {
                out.write(((bits ushr (i * 8)) and 0xFFL).toInt())
            }
        }

        fun writeBytes(fieldNumber: Int, bytes: ByteArray) {
            writeTag(fieldNumber, 2)
            writeVarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun writeString(fieldNumber: Int, value: String) {
            writeBytes(fieldNumber, value.toByteArray(Charsets.UTF_8))
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    /** `CanonicDeviceId` (Luby): field 1 = id (string) */
    private fun encodeCanonicId(canonicId: String): ByteArray = WireWriter().apply {
        writeString(1, canonicId)
    }.toByteArray()

    /** `SpotDeviceIdentifier` (Lvrt): field 1 = CanonicDeviceId */
    private fun encodeSpotDeviceId(canonicId: String): ByteArray = WireWriter().apply {
        writeBytes(1, encodeCanonicId(canonicId))
    }.toByteArray()

    /**
     * `DeviceIdentifier` (Lvqs):
     * - field 2 = DeviceType.SPOT_DEVICE (2)
     * - field 3 = SpotDeviceIdentifier (oneof)
     */
    fun encodeDeviceIdentifier(canonicId: String): ByteArray = WireWriter().apply {
        writeInt32(2, 2) // SPOT_DEVICE (Lvqu.d = 2; 3 is TEST_DEVICE_TYPE)
        writeBytes(3, encodeSpotDeviceId(canonicId))
    }.toByteArray()

    private const val AIRPODS_ICON_URL =
        "https://store.storeimages.cdn-apple.com/4982/as-images.apple.com/is/MTJV3?wid=400&hei=400&fmt=png-alpha"

    /**
     * `Device` (Lvqr):
     * - field 1 = DeviceIdentifier
     * - field 4 = SpotDeviceInfo (Lvqo)
     * - field 5 = name
     * - field 6 = DeviceIcon (Lvqm): field 1 = imageUrl
     * - field 8 = DeviceType.SPOT_DEVICE (2)
     */
    fun encodeSpotDevice(state: FindHubAirPodsState): ByteArray {
        val deviceInfo = WireWriter().apply {
            writeString(1, "Apple")
            writeInt32(2, 2) // DEVICE_TYPE_HEADPHONES
        }.toByteArray()

        val capabilities = WireWriter().apply {
            writeBool(1, true)
            writeBool(4, true)
            writeBool(7, true)
            writeBool(8, true)
        }.toByteArray()

        val spotDevice = WireWriter().apply {
            writeBytes(1, encodeCanonicId(state.canonicId))
            writeBytes(2, deviceInfo)
            writeBytes(11, capabilities)
            writeString(20, state.deviceName)
            writeString(21, AIRPODS_ICON_URL)
        }.toByteArray()

        val spotDeviceInfo = WireWriter().apply {
            writeBytes(1, spotDevice)
        }.toByteArray()

        val deviceIcon = WireWriter().apply {
            writeString(1, AIRPODS_ICON_URL)
        }.toByteArray()

        return WireWriter().apply {
            writeBytes(1, encodeDeviceIdentifier(state.canonicId))
            writeBytes(4, spotDeviceInfo)
            writeString(5, state.deviceName)
            writeBytes(6, deviceIcon)
            writeInt32(8, 2) // SPOT_DEVICE
        }.toByteArray()
    }

    /**
     * `LocationReport` (Ludp) for Spot `LocateActionHandler.l(Ludp, Lvqs, Optional, Optional)`:
     * - field 1 = Lucw (GeoLocationWrapper):
     *     - field 9 (oneof) = Ludh (GeoLocation):
     *         - field 1 (sfixed32) = latitudeE7
     *         - field 2 (sfixed32) = longitudeE7
     *         - field 4 (float)    = accuracyMeters
     * - field 2 = google.protobuf.Timestamp (Lvdx):
     *     - field 1 (int64) = seconds
     *     - field 2 (int32) = nanos
     * - field 8 (enum) = 1 (CROWDSOURCED / LAST_KNOWN)
     * - field 12 (bool) = true (isOwnReport)
     */
    fun encodeLocationReport(
        lat: Double,
        lng: Double,
        accuracyMeters: Float,
        timestampMs: Long
    ): ByteArray {
        val geo = WireWriter().apply {
            writeSFixed32(1, (lat * 1e7).toInt())
            writeSFixed32(2, (lng * 1e7).toInt())
            writeFloat(4, accuracyMeters.coerceAtLeast(5f))
        }.toByteArray()

        val geoWrapper = WireWriter().apply {
            writeBytes(9, geo)
            writeInt32(11, 1) // status = CROWDSOURCED / VALID
        }.toByteArray()

        val tsMs = if (timestampMs > 0L) timestampMs else System.currentTimeMillis()
        val timestamp = WireWriter().apply {
            writeInt64(1, tsMs / 1000L)
            writeInt32(2, ((tsMs % 1000L) * 1_000_000L).toInt())
        }.toByteArray()

        return WireWriter().apply {
            writeBytes(1, geoWrapper)
            writeBytes(2, timestamp)
            writeInt32(8, 0) // DEVICE_COMPONENT_UNSPECIFIED
            writeBool(12, true)
        }.toByteArray()
    }

    /**
     * `CleartextLocation` (Lvqi):
     * - field 1 = google.type.LatLng (Lvnt): field 1 = lat (double), field 2 = lng (double)
     * - field 2 = accuracyMeters (float)
     */
    fun encodeCleartextLocation(lat: Double, lng: Double, accuracyMeters: Float): ByteArray {
        val latLng = WireWriter().apply {
            writeDouble(1, lat)
            writeDouble(2, lng)
        }.toByteArray()
        return WireWriter().apply {
            writeBytes(1, latLng)
            writeFloat(2, accuracyMeters.coerceAtLeast(1f))
        }.toByteArray()
    }

    /**
     * Parses raw protobuf bytes using Find Hub's obfuscated `GeneratedMessageLite` class.
     * Finds the static `DEFAULT_INSTANCE` field of the class itself and invokes the static
     * `parseFrom(GeneratedMessageLite, byte[])` on its superclass (`GeneratedMessageLite`).
     */
    fun parseProto(protoClass: Class<*>, bytes: ByteArray): Any? {
        val defaultInstance = protoClass.declaredFields.firstOrNull { f ->
            java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == protoClass
        }?.apply { isAccessible = true }?.get(null) ?: return null

        val baseClass = protoClass.superclass ?: return null
        val parseFrom = baseClass.declaredMethods.firstOrNull { m ->
            java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                m.parameterCount == 2 &&
                m.parameterTypes[0] == baseClass &&
                m.parameterTypes[1] == ByteArray::class.java &&
                m.returnType == baseClass
        }?.apply { isAccessible = true } ?: return null

        return parseFrom.invoke(null, defaultInstance, bytes)
    }
}
