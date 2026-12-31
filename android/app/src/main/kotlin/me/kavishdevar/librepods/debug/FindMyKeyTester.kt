/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.debug

import me.kavishdevar.librepods.core.bluetooth.ble.startBudgetedScan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Verifies imported key material live against the device's BLE advertisements.
 *
 * Two paths, depending on the tracker's state:
 *
 * - **Separated** (`0x004C`, subtype `12 19`): 25-byte payload; combined with the MAC to
 *   reconstruct the 28-byte `advKey` and matched via [BeaconRatchet.matchAdvertisementKey].
 * - **Near-Owner** (DULT service `0xFCB2`): the MAC address itself carries the first
 *   6 bytes of the current key (`(advKey[0] | 0xC0) ‖ advKey[1..5]`) — allowing the
 *   ratchet to be verified immediately without waiting for separated mode.
 */
class FindMyKeyTester(private val context: Context) {

    companion object {
        private const val APPLE_COMPANY_ID = 0x004C
        private const val APPLE_SUBTYPE_OFFLINE_FINDING = 0x12
        private const val OFFLINE_FINDING_PAYLOAD_LEN = 0x19
        private const val DULT_UUID_16 = 0xFCB2
        private const val SCAN_DURATION_MS = 20_000L

        val UUID_DULT: UUID = UUID.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")

        /** `ScanRecord.getServiceData` expects a [ParcelUuid]. */
        private val DULT_PARCEL: ParcelUuid = ParcelUuid.fromString(UUID_DULT.toString())
    }

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log = _log.asStateFlow()

    private val handler = Handler(Looper.getMainLooper())
    private var scanning = false
    private var materials: List<BeaconKeyMaterial> = emptyList()
    private val alreadyLogged = mutableSetOf<String>()

    private fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        _log.value = _log.value + "$stamp  $message"
    }

    fun clear() {
        _log.value = emptyList()
        alreadyLogged.clear()
    }

    /**
     * Imports the pasted export text and reports clearly when nothing usable was found —
     * instead of only showing "0 record(s)".
     */
    fun importFrom(text: String) {
        if (text.isBlank()) {
            log("ERROR: no text pasted")
            return
        }
        val parsed = me.kavishdevar.librepods.core.findmy.FindMyKeyImport.parse(text)
        if (parsed.isEmpty()) {
            log(
                "ERROR: no complete records — expected privateKey (28 B, also as " +
                    "public-key prefix) and sharedSecret (32 B)"
            )
            return
        }
        setMaterials(parsed)
    }

    /** Appends a multi-line external report (e.g. Python smoke test) to the log. */
    fun appendReport(title: String, report: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val block = mutableListOf("$stamp  $title")
        report.lines().filter { it.isNotBlank() }.forEach { block += "        $it" }
        _log.value = _log.value + block
    }

    fun setMaterials(list: List<BeaconKeyMaterial>) {
        materials = list
        log("Material loaded: ${list.size} record(s)")
        list.forEachIndexed { index, material ->
            val anchor = material.ratchetAnchorEpochMs
            log(
                "  #$index d₀=${material.privateKey.hexHead()} " +
                    "SK₀=${material.sharedSecret.hexHead()} " +
                    "secondary=${if (material.secondarySharedSecret != null) "yes" else "no"} " +
                    "anchor=${if (anchor != null) isoDate(anchor) else "missing"}"
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun scanAndCompare() {
        if (materials.isEmpty()) {
            log("ERROR: no key material — paste and import an export first")
            return
        }
        stop()

        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            log("ERROR: Bluetooth is off")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            log("ERROR: no LE scanner available")
            return
        }

        alreadyLogged.clear()
        scanning = true
        log("Scan (${SCAN_DURATION_MS / 1000} s) — looking for 0x004C/0x12 and DULT 0xFCB2 …")

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        handler.postDelayed({
            stop()
            if (!_log.value.any { it.contains("MATCH") }) {
                log("Scan finished without MATCH — check key material/time anchor (log above)")
            } else {
                log("Scan finished (match found)")
            }
        }, SCAN_DURATION_MS)

        try {
            scanner.startBudgetedScan(null, settings, scanCallback)
        } catch (t: Throwable) {
            scanning = false
            log("ERROR in startScan: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!scanning) return
        scanning = false
        try {
            context.getSystemService(BluetoothManager::class.java).adapter
                ?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val mac = result.device.address.toMacBytes() ?: return
            val macText = result.device.address
            val now = System.currentTimeMillis()

            record.getManufacturerSpecificData(APPLE_COMPANY_ID)?.let { mfg ->
                val payload = extractOfflineFindingPayload(mfg) ?: return@let
                val advKey = reconstructAdvertisementKey(mac, payload)

                if (alreadyLogged.add("0x12:$macText")) {
                    log(
                        "0x12 $macText rssi=${result.rssi} status=${payload[0].hex()} " +
                            "advKey=${advKey.hexHead()}…${advKey.hexTail()} expected step=${expectedStep(now)}"
                    )
                }

                val match = BeaconRatchet.matchAdvertisementKey(materials, advKey, now)
                if (match != null) {
                    log(
                        "MATCH ${match.kind.name.lowercase()} step=${match.step} " +
                            "(delta=${match.delta}) material#${match.materialIndex} mac=$macText"
                    )
                }
            }

            val dult = record.getServiceData(DULT_PARCEL)
            if (dult != null) {
                if (alreadyLogged.add("dult:$macText")) {
                    log(
                        "DULT $macText rssi=${result.rssi} data=${dult.hex()} expected step=${expectedStep(now)}"
                    )
                }
                val match = BeaconRatchet.matchMacPrefix(materials, mac, now)
                if (match != null) {
                    log(
                        "MATCH primary (MAC prefix) step=${match.step} (delta=${match.delta}) " +
                            "material#${match.materialIndex} mac=$macText"
                    )
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("onScanFailed: errorCode=$errorCode")
        }
    }

    /**
     * Walks the Apple TLVs instead of assuming index 0.
     *
     * `getManufacturerSpecificData(0x004C)` returns the bytes **after** `4C 00` and may
     * contain multiple Continuity subframes. Type `0x12` exists both as `12 02`
     * (Near-Owner, without key) and as `12 19` (Separated, 25 bytes with key) — the
     * length check separates both cases.
     */
    internal fun extractOfflineFindingPayload(mfgData: ByteArray): ByteArray? {
        var index = 0
        while (index + 1 < mfgData.size) {
            val type = mfgData[index].toInt() and 0xFF
            val length = mfgData[index + 1].toInt() and 0xFF
            val start = index + 2
            if (start + length > mfgData.size) break
            if (type == APPLE_SUBTYPE_OFFLINE_FINDING && length == OFFLINE_FINDING_PAYLOAD_LEN) {
                return mfgData.copyOfRange(start, start + length)
            }
            index = start + length
        }
        return null
    }

    /**
     * Reconstructs the 28-byte key from the MAC address and 25-byte payload.
     *
     * `advKey[0]` combines the lower 6 bits of the MAC with the upper 2 bits from `p[23]`,
     * `advKey[1..5]` come from the MAC, and `advKey[6..27]` come from `p[1..22]` (`p[0]` is
     * the status byte).
     */
    internal fun reconstructAdvertisementKey(mac: ByteArray, payload: ByteArray): ByteArray {
        require(mac.size == 6) { "MAC must be 6 bytes" }
        require(payload.size == OFFLINE_FINDING_PAYLOAD_LEN) {
            "Payload must be $OFFLINE_FINDING_PAYLOAD_LEN bytes"
        }

        val advKey = ByteArray(BeaconRatchet.ADV_KEY_BYTES)
        advKey[0] = ((mac[0].toInt() and 0x3F) or ((payload[23].toInt() and 0x03) shl 6)).toByte()
        System.arraycopy(mac, 1, advKey, 1, 5)
        System.arraycopy(payload, 1, advKey, 6, 22)
        return advKey
    }

    /** Expected time window for the first key material — for logging only. */
    private fun expectedStep(now: Long): String {
        val anchor = materials.firstOrNull()?.ratchetAnchorEpochMs ?: return "n/a"
        return ((now - anchor) / (15 * 60 * 1000L)).toString()
    }

    private fun isoDate(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))

    private fun String.toMacBytes(): ByteArray? {
        val parts = split(':')
        if (parts.size != 6) return null
        return try {
            ByteArray(6) { parts[it].toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun ByteArray.hex(): String = joinToString(" ") { "%02x".format(it) }

    private fun ByteArray.hexHead(): String =
        take(4).joinToString("") { "%02x".format(it) }

    private fun ByteArray.hexTail(): String =
        takeLast(4).joinToString("") { "%02x".format(it) }

    private fun Byte.hex(): String = "%02x".format(this)
}
