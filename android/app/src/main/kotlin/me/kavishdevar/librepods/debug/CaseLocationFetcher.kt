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

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyFetcher
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.core.findmy.FindMyReportDecryptor
import me.kavishdevar.librepods.core.findmy.FindMySighting
import me.kavishdevar.librepods.core.findmy.mergeSightings
import me.kavishdevar.librepods.findmy.AnisetteHeaders
import me.kavishdevar.librepods.findmy.FindMyPython
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** How a location refresh ended, so callers do not have to interpret the log. */
enum class FindMyRefreshResult { UPDATED, NO_SIGHTINGS, NO_KEYS, SIGN_IN_REQUIRED, FAILED }

/**
 * Fetches the location of an imported beacon from Apple's network.
 *
 * <p><b>How it works.</b> All ratchet steps for the selected time window are derived
 * (primary: 15 minutes, secondary: 24 hours), each identifier `SHA256(advKey)` is stored
 * alongside its `dᵢ` in a lookup table, and the identifiers are sent to `acsnservice/fetch`
 * in batches of at most 256. Each returned report is decrypted with the exact `dᵢ` matching
 * its identifier — without that mapping it would be unreadable.
 *
 * <p><b>Why a wide window.</b> A narrow window around "now" legitimately returns
 * `results: []` as long as the beacon is within range of the owner's iPhone, since no
 * third-party sightings are generated then. Only across 24 hours — or better, 7 days — are
 * the moments when it was away included.
 *
 * <p><b>No tokens in logs.</b> Only status codes, counts, timestamps, and coordinates are
 * logged. `searchPartyToken` and the Anisette headers stay inside the request.
 */
class CaseLocationFetcher(
    private val context: Context,
    private val keyVault: FindMyKeyVault,
    private val accountVault: FindMyKeyVault,
    private val locationVault: FindMyKeyVault,
    private val anisette: AnisetteHeaders?,
    /**
     * Fetches a fresh token on HTTP 401 — or returns `null` if a fresh sign-in is required.
     *
     * Without this hook, the user would have to repeat the full sign-in flow when a token
     * expires, even while the session is still alive in the same app run.
     */
    private val refreshToken: (suspend () -> String?)? = null
) {

    private val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /**
     * @param hours time window in hours (24 or 168)
     * @param preferredName preferred record name — "Case" for the AirPods case
     */
    suspend fun run(
        hours: Long,
        preferredName: String = "Case",
        log: (String) -> Unit
    ): FindMyRefreshResult = withContext(Dispatchers.IO) {
        val keysPayload = keyVault.load()
        if (keysPayload == null) {
            log("No Find My keys stored - sign in to iCloud and recover them first")
            return@withContext FindMyRefreshResult.NO_KEYS
        }
        val accountPayload = accountVault.load()
        if (accountPayload == null) {
            log("No iCloud session stored - sign in first")
            return@withContext FindMyRefreshResult.SIGN_IN_REQUIRED
        }

        val account = runCatching { JSONObject(accountPayload) }.getOrNull()
        val dsid = account?.optString("dsid").orEmpty()
        val token = account?.optString("searchPartyToken").orEmpty()
        if (dsid.isEmpty() || token.isEmpty()) {
            log("iCloud session is incomplete - sign in again")
            return@withContext FindMyRefreshResult.SIGN_IN_REQUIRED
        }
        log("Account: dsid ok, token len=${token.length}")

        val entries = materials(keysPayload)
        if (entries.isEmpty()) {
            log("No usable Find My keys stored")
            return@withContext FindMyRefreshResult.NO_KEYS
        }
        // **Query all records, not just one.** Case, left bud, and right bud are sighted
        // independently; querying only the case leaves two-thirds of possible reports behind.
        // The iPhone record is excluded — it is the owner's own device and by definition
        // never produces third-party sightings.
        val targets = entries.filterNot { it.second.equals("iPhone", true) }

        val now = System.currentTimeMillis()
        val start = now - hours * 3_600_000L

        val ids = LinkedHashMap<String, BeaconRatchet.DerivedKey>()
        val namesById = HashMap<String, String>()
        // **One entry per accessory**, not all IDs combined: the reference sends
        // `for device_keys in devices`. Case, left, and right are three entries there.
        val deviceSets = ArrayList<FindMyFetcher.DeviceKeySet>()
        var primaryTotal = 0
        var secondaryTotal = 0

        targets.forEach { (material, name) ->
            val anchor = material.ratchetAnchorEpochMs
            if (anchor == null) {
                log("$name: no time anchor — skipped")
                return@forEach
            }
            // Small buffer on both sides: the device clock and Apple's time window do not
            // match exactly, so a report right on the boundary might otherwise go unmatched.
            // No keys exist before the anchor — hence the lower bound at 0.
            val primaryFrom = (((start - anchor) / PRIMARY_STEP_MS).toInt() - 1).coerceAtLeast(0)
            val primaryTo = (((now - anchor) / PRIMARY_STEP_MS).toInt() + 1).coerceAtLeast(0)
            val secondaryFrom = (((start - anchor) / SECONDARY_STEP_MS).toInt() - 1).coerceAtLeast(0)
            val secondaryTo = (((now - anchor) / SECONDARY_STEP_MS).toInt() + 1).coerceAtLeast(0)

            val primary = BeaconRatchet.deriveRange(material, primaryFrom, primaryTo)
            val secondary = BeaconRatchet.deriveSecondaryRange(material, secondaryFrom, secondaryTo)

            primary.forEach {
                ids[idOf(it)] = it; namesById[idOf(it)] = name
            }
            secondary.forEach {
                ids[idOf(it)] = it; namesById[idOf(it)] = name
            }
            // Split when there are more than 256 IDs; every chunk keeps the same name.
            primary.chunked(MAX_IDS_PER_REQUEST).forEach { chunk ->
                deviceSets += FindMyFetcher.DeviceKeySet(
                    primary = chunk.map { it.idHash },
                    secondary = secondary.map { it.idHash }
                )
            }
            primaryTotal += primary.size
            secondaryTotal += secondary.size
            log(
                "$name: anchor ${iso.format(Date(anchor))} · primary $primaryFrom..$primaryTo " +
                    "(${primary.size}) · secondary $secondaryFrom..$secondaryTo (${secondary.size})"
            )
        }

        if (ids.isEmpty()) {
            log("Could not derive any key IDs")
            return@withContext FindMyRefreshResult.FAILED
        }
        log(
            "Window: $hours h · ${targets.size} record(s) · primary $primaryTotal · " +
                "secondary $secondaryTotal · IDs ${ids.size} · ${deviceSets.size} entry/entries"
        )

        // **Without Anisette headers, Apple returns 401 with an empty body.** That looks like an
        // expired token, but is actually missing machine attestation — so abort here instead of
        // sending a request guaranteed to fail.
        // **The Anisette source only exists once the bridge has been used.** It is created in
        // `FindMyPython.ensureStarted`, which previously was only called during login — so after
        // a restart, "no Anisette source" appeared and the fetch aborted even though the stored
        // token was valid. Initialize it on demand here instead of forcing the user to sign in again.
        val source = anisette ?: run {
            log("Initializing Anisette source …")
            FindMyPython.ensureStarted(context)
            FindMyPython.anisette()
        }
        val headers = anisetteHeaders(source, log)
            ?: return@withContext FindMyRefreshResult.FAILED

        val authorization = "Basic " + Base64.encodeToString(
            "$dsid:$token".toByteArray(Charsets.UTF_8), Base64.NO_WRAP
        )
        var httpStatus = 0
        var received = 0
        val sightings = mutableListOf<FindMySighting>()

        // Single retry after refreshing the token. Kept as state rather than recursion:
        // a self-call inside `withContext` tripped up type inference, and a flag makes the
        // intent explicit — "refresh at most once".
        var tokenRenewed = false
        var authorizationHeader = authorization

        run {
            var result = FindMyFetcher.fetch(
                authorizationHeader = authorizationHeader,
                devices = deviceSets,
                startDateEpochMs = start,
                endDateEpochMs = now,
                extraHeaders = headers
            )

            if (result.httpStatus == 401 && !tokenRenewed && refreshToken != null) {
                tokenRenewed = true
                log("HTTP 401 - refreshing token …")
                val renewed = runCatching { refreshToken.invoke() }.getOrNull()
                val freshHeader = renewed?.let { newSnapshot ->
                    val json = runCatching { JSONObject(newSnapshot) }.getOrNull()
                    val newToken = json?.optString("searchPartyToken").orEmpty()
                    val newDsid = json?.optString("dsid").orEmpty()
                    if (json?.optBoolean("ok") == true && newToken.isNotEmpty()) {
                        "Basic " + Base64.encodeToString(
                            "${newDsid.ifEmpty { dsid }}:$newToken".toByteArray(Charsets.UTF_8),
                            Base64.NO_WRAP
                        )
                    } else {
                        null
                    }
                }
                if (freshHeader != null) {
                    authorizationHeader = freshHeader
                    log("Token refreshed - retrying fetch")
                    result = FindMyFetcher.fetch(
                        authorizationHeader = authorizationHeader,
                        devices = deviceSets,
                        startDateEpochMs = start,
                        endDateEpochMs = now,
                        extraHeaders = headers
                    )
                }
            }

            httpStatus = result.httpStatus
            // **Always show what came back** — even with 0 hits. Otherwise "nobody saw it"
            // cannot be distinguished from "parser is looking at the wrong JSON key".
            result.summary?.let { log("Response: $it") }
            if (result.error != null) {
                // HTTP 401 with headers **present** means the stored token is no longer valid.
                // That is the one case where a new sign-in is truly needed — and the log should
                // distinguish it from "missing headers".
                val hint = if (httpStatus == 401) {
                    " - token expired, sign in again"
                } else {
                    ""
                }
                log("HTTP $httpStatus · ${result.error}$hint")
                return@withContext if (httpStatus == 401) {
                    FindMyRefreshResult.SIGN_IN_REQUIRED
                } else {
                    FindMyRefreshResult.FAILED
                }
            }
            received += result.reports.size

            result.reports.forEach { report ->
                if (report.statusCode != 0) {
                    log("Report with statusCode=${report.statusCode} — skipped")
                    return@forEach
                }

                val key = ids[report.id]
                if (key == null) {
                    // The identifier does not match any derived key. That can be caused by
                    // Base64 formatting (padding, URL-safe) — log its length and prefix
                    // instead of silently dropping it.
                    log(
                        "Unmatched ID: len=${report.id.length} " +
                            "id=${report.id.take(12)}…"
                    )
                    return@forEach
                }

                val payload = runCatching {
                    Base64.decode(report.payloadBase64, Base64.DEFAULT)
                }.getOrNull()
                if (payload == null) {
                    log("Payload could not be decoded (len=${report.payloadBase64.length})")
                    return@forEach
                }

                val clear = FindMyReportDecryptor.decrypt(key.privateKeyD, payload)
                if (clear == null) {
                    // Layout diagnostic: does the length match, and is 0x04 at the expected
                    // offset? In 89-byte payloads the extra byte sits right after the timestamp.
                    val b4 = payload.getOrNull(4)?.toInt()?.and(0xFF)
                    val b5 = payload.getOrNull(5)?.toInt()?.and(0xFF)
                    val b6 = payload.getOrNull(6)?.toInt()?.and(0xFF)
                    log(
                        "could not decrypt: payload=${payload.size} B " +
                            "data[4]=0x%02X data[5]=0x%02X data[6]=0x%02X".format(b4, b5, b6)
                    )
                    return@forEach
                }

                sightings += FindMySighting(
                    record = namesById[report.id].orEmpty(),
                    publishedAtEpochMs = clear.publishedAtEpochMs,
                    latitude = clear.latitude,
                    longitude = clear.longitude,
                    accuracyMeters = clear.horizontalAccuracyMeters,
                    confidence = clear.confidence,
                    step = key.index,
                    extended = clear.extended
                )
            }
        }

        log(
            "HTTP $httpStatus · $primaryTotal primary + $secondaryTotal secondary in " +
                "${deviceSets.size} entry/entries · $received report(s), " +
                "${sightings.size} decrypted"
        )

        val newest = sightings.maxByOrNull { it.publishedAtEpochMs }
        if (newest == null) {
            log("no report in window — normal for $hours h if it stayed near an iPhone")
            return@withContext FindMyRefreshResult.NO_SIGHTINGS
        }
        log(
            "newest: ${iso.format(Date(newest.publishedAtEpochMs))} · " +
                "${"%.6f".format(Locale.US, newest.latitude)}, " +
                "${"%.6f".format(Locale.US, newest.longitude)} · " +
                "±${newest.accuracyMeters} m · confidence ${newest.confidence} · " +
                "${newest.record}, step ${newest.step}" +
                if (newest.extended) " · 89-byte" else ""
        )

        // **Persist for display.** The report above disappears with the log; the
        // location should survive a restart without needing to fetch again.
        // Merged with earlier sightings, so a component without a new report keeps its last location.
        val saved = runCatching {
            locationVault.save(serialise(hours, mergeSightings(storedSightings(), sightings)))
        }
            .onSuccess { log("Location saved (" + FindMyKeyVault.LOCATION_PATH + ")") }
            .onFailure { log("Could not save location: " + it.javaClass.simpleName) }
        if (saved.isSuccess) FindMyRefreshResult.UPDATED else FindMyRefreshResult.FAILED
    }

    private fun storedSightings(): List<FindMySighting> = runCatching {
        val reports = JSONObject(locationVault.load() ?: return emptyList()).getJSONArray("reports")
        (0 until reports.length()).map { reports.getJSONObject(it) }.map {
            FindMySighting(
                record = it.optString("record"),
                publishedAtEpochMs = it.getLong("publishedAt"),
                latitude = it.getDouble("latitude"),
                longitude = it.getDouble("longitude"),
                accuracyMeters = it.optInt("accuracy"),
                confidence = it.optInt("confidence"),
                step = it.optInt("step", -1),
                extended = it.optBoolean("extended")
            )
        }
    }.getOrDefault(emptyList())

    /** Found sightings as JSON — newest first. */
    private fun serialise(hours: Long, sightings: List<FindMySighting>): String {
        val array = org.json.JSONArray()
        sightings.forEach { sighting ->
            array.put(
                JSONObject()
                    .put("publishedAt", sighting.publishedAtEpochMs)
                    .put("latitude", sighting.latitude)
                    .put("longitude", sighting.longitude)
                    .put("accuracy", sighting.accuracyMeters)
                    .put("confidence", sighting.confidence)
                    // Which record it belonged to, kept separate from the ratchet step: the UI
                    // groups by record (Case / left / right), while the step is diagnostic only.
                    .put("record", sighting.record)
                    .put("step", sighting.step)
                    .put("extended", sighting.extended)
            )
        }
        return JSONObject()
            .put("fetchedAt", System.currentTimeMillis())
            .put("hours", hours)
            .put("reports", array)
            .toString()
    }

    private fun idOf(key: BeaconRatchet.DerivedKey): String =
        Base64.encodeToString(key.idHash, Base64.NO_WRAP)

    /** Reads record names from the vault payload since [BeaconKeyMaterial] carries none. */
    private fun materials(payload: String): List<Pair<BeaconKeyMaterial, String>> {
        val parsed = FindMyKeyImport.parse(payload)
        if (parsed.isEmpty()) return emptyList()
        val records = runCatching {
            val array = JSONObject(payload).optJSONArray("beacons")
            (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }
        }.getOrDefault(emptyList())

        // Material and record ordering match: import only drops records without key
        // material, and none of those exist in the vault.
        return parsed.mapIndexed { index, material ->
            val name = records.getOrNull(index)?.optString("name").orEmpty()
            material to name.ifEmpty { "#" + index }
        }
    }

    /**
     * Fetches a fresh set of Anisette headers — or reports why none are available.
     *
     * <p>The earlier `getOrNull()` path caused HTTP 401s: an emulator failure turned into
     * an empty map, and the request went out without `X-Apple-I-MD`. Missing headers must
     * not be silently ignored.
     */
    private fun anisetteHeaders(
        source: AnisetteHeaders?,
        log: (String) -> Unit
    ): Map<String, String>? {
        if (source == null) {
            log("No Anisette source - Apple answers 401 without its headers")
            return null
        }
        val json = runCatching { source.headersJson(false, "") }
            .onFailure {
                log("Anisette headers failed: ${it.javaClass.simpleName}: ${it.message}")
            }
            .getOrNull()
        if (json.isNullOrBlank()) {
            log("Anisette headers empty - request aborted")
            return null
        }
        val map = runCatching {
            val object0 = JSONObject(json)
            object0.keys().asSequence().associateWith { object0.optString(it) }
        }.getOrNull()
        if (map.isNullOrEmpty()) {
            log("Anisette headers unreadable - request aborted")
            return null
        }
        log(
            "Anisette: ${map.size} headers (MD len=${map["X-Apple-I-MD"]?.length ?: 0}, " +
                "MD-M len=${map["X-Apple-I-MD-M"]?.length ?: 0})"
        )
        return map
    }

    private companion object {
        const val MAX_IDS_PER_REQUEST = 256
        const val PRIMARY_STEP_MS = 15L * 60_000L
        const val SECONDARY_STEP_MS = 24L * 60L * 60_000L
    }
}
