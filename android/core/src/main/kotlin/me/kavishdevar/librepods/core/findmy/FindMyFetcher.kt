/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * A location report as returned by Apple — still **encrypted**.
 *
 * The coordinates reside in [payloadBase64] and can only be decrypted using the private
 * beacon key `dᵢ` of the matching time window. This type is intentionally kept raw: it proves
 * that fetching works and separates networking concerns from cryptography.
 */
data class RawLocationReport(
    val id: String,
    val publishedAtEpochMs: Long,
    val statusCode: Int,
    val payloadBase64: String
)

/**
 * Result of a fetch request.
 *
 * @param httpStatus 200 = token valid and request processed. 401 = token rejected
 *   (typically when the Anisette machine ID does not match the client platform). 0 = the
 *   request never reached the network.
 * @param error Only set when no response could be evaluated at all.
 */
data class FindMyFetchResult(
    val httpStatus: Int,
    val reports: List<RawLocationReport> = emptyList(),
    val error: String? = null,
    /**
     * What the response **structurally** contained — length, keys, entry count.
     *
     * Without this, "0 reports" is indistinguishable from "parser looking at the wrong key":
     * both look identical in logs.
     */
    val summary: String? = null
) {
    val isSuccess: Boolean get() = httpStatus == 200 && error == null
}

/**
 * Fetches location reports from Apple's Find My backend.
 *
 * Flow, as publicly documented and verified in OpenHaystack/FindMy.py:
 *
 * ```text
 * POST https://gateway.icloud.com/acsnservice/fetch
 * Authorization: Basic base64("<dsid>:<searchPartyToken>")
 * Body: {"search": [{"startDate": <ms>, "endDate": <ms>,
 *                   "ids": ["<base64(SHA256(publicKey.X||Y))>", …]}]}
 * ```
 *
 * Important: the identifier is derived from `Pᵢ.X`. It cannot be computed from the 28-byte
 * over-the-air beacon without the master key material, which is why [BeaconKeySource] supplies
 * `d₀`/`SK₀` rather than the beacon itself.
 *
 * Fetching alone is not enough: without `dᵢ` the payload remains unreadable. This class
 * therefore performs exactly one step — and reports truthfully what the backend returned.
 */
object FindMyFetcher {

    private const val TAG = "FindMyFetcher"
    /**
     * The **v2** endpoint, not `acsnservice/fetch`.
     *
     * The legacy path accepts `{"search": [{"ids": …}]}` and replies with HTTP 200 and an
     * empty `results` array — a meaningless success. The reference implementation (FindMy.py,
     * `_ENDPOINT_REPORTS_FETCH`) hits this URL and sends `primaryIds`/`secondaryIds`
     * separately because the server handles the two ratchets differently.
     */
    private const val ENDPOINT = "https://gateway.icloud.com/findmyservice/v2/fetch"

    /** Apple's own client bundle identifier; without it, the service treats the request differently. */
    private const val CLIENT_BUNDLE = "com.apple.icloud.searchpartyuseragent"

    /** Retry count for HTTP 200 with an empty body (FindMy.py #185). */
    private const val MAX_ATTEMPTS = 5

    /**
     * Identifiers for **one** device.
     *
     * One entry per device, not all combined: the reference sends `for device_keys in devices`
     * and places one accessory's `primaryIds`/`secondaryIds` per entry. Case, left bud, and
     * right bud are three separate entries.
     */
    data class DeviceKeySet(
        val primary: List<ByteArray>,
        val secondary: List<ByteArray>
    )

    /**
     * @param authorizationHeader complete `Authorization` header value, i.e.
     *   `Basic <base64(dsid:searchPartyToken)>`. Passed manually as long as there is no
     *   Anisette login.
     * @param devices one entry per accessory (case, left, right), containing `SHA256(Pᵢ.X)`
     *   lookup hashes of rotated public keys (see [BeaconRatchet.DerivedKey.idHash]).
     * @param extraHeaders additional headers — the Anisette values (`X-Apple-I-MD`,
     *   `X-Mme-Device-Id`, …). Without them, the backend responds with 401/403: `Basic` auth
     *   alone identifies only the account, not the requesting machine.
     */
    fun fetch(
        authorizationHeader: String,
        devices: List<DeviceKeySet>,
        startDateEpochMs: Long,
        endDateEpochMs: Long,
        timeoutMs: Int = 20_000,
        extraHeaders: Map<String, String> = emptyMap()
    ): FindMyFetchResult {
        if (authorizationHeader.isBlank()) {
            return FindMyFetchResult(0, error = "Authorization missing")
        }
        val all = devices.flatMap { it.primary + it.secondary }
        if (all.isEmpty()) return FindMyFetchResult(0, error = "no key hashes given")
        if (all.any { it.size != BeaconRatchet.ID_HASH_BYTES }) {
            return FindMyFetchResult(
                0,
                error = "every Find My ID must be ${BeaconRatchet.ID_HASH_BYTES} bytes long"
            )
        }
        if (startDateEpochMs > endDateEpochMs) {
            return FindMyFetchResult(0, error = "invalid time window")
        }

        fun encode(values: List<ByteArray>) = JSONArray().apply {
            values.forEach { put(Base64.getEncoder().encodeToString(it)) }
        }

        val fetchEntries = JSONArray()
        devices.forEach { device ->
            fetchEntries.put(
                JSONObject().apply {
                    put("ownedDeviceIds", JSONArray())
                    put("keyType", 1)
                    put("startDate", startDateEpochMs)
                    put("startDateSecondary", startDateEpochMs)
                    put("endDate", endDateEpochMs)
                    put("primaryIds", encode(device.primary))
                    put("secondaryIds", encode(device.secondary))
                }
            )
        }
        val body = JSONObject()
            .put(
                "clientContext",
                JSONObject()
                    .put("clientBundleIdentifier", CLIENT_BUNDLE)
                    .put("policy", "foregroundClient")
            )
            .put("fetch", fetchEntries)
            .toString()

        for (attempt in 1..MAX_ATTEMPTS) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Authorization", authorizationHeader)
                    extraHeaders.forEach { (name, value) ->
                        if (value.isNotBlank()) setRequestProperty(name, value)
                    }
                }
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val status = connection.responseCode
                val stream =
                    if (status in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()

                if (status !in 200..299) {
                    Log.w(TAG, "fetch: HTTP $status – ${text.take(200)}")
                    return FindMyFetchResult(status, error = "HTTP $status: ${text.take(200)}")
                }

                // **Apple occasionally responds with HTTP 200 and an empty body.** This does not
                // mean "no reports", it is a known server glitch (FindMy.py #185); the reference
                // retries up to five times with increasing backoff.
                if (text.isBlank()) {
                    if (attempt < MAX_ATTEMPTS) {
                        Log.w(TAG, "fetch: 200 with empty body, attempt $attempt")
                        Thread.sleep(2_000L * attempt)
                        continue
                    }
                    return FindMyFetchResult(status, error = "200 with empty body (5 attempts)")
                }

                return FindMyFetchResult(
                    status,
                    reports = parse(text),
                    summary = describe(text)
                )
            } catch (t: Throwable) {
                Log.e(TAG, "fetch failed", t)
                return FindMyFetchResult(0, error = "${t.javaClass.simpleName}: ${t.message}")
            } finally {
                connection?.disconnect()
            }
        }
        return FindMyFetchResult(0, error = "unreachable")
    }

    /** Short structural summary of the response for diagnostics — no payloads, no secrets. */
    private fun describe(json: String): String {
        if (json.isBlank()) return "empty"
        return runCatching {
            val root = JSONObject(json)
            val keys = root.keys().asSequence().toList()
            val locations = root.optJSONObject("acsnLocations")
            val entries = locations?.optJSONArray("locationPayload")
            var payloads = 0
            if (entries != null) {
                for (i in 0 until entries.length()) {
                    val entry = entries.optJSONObject(i) ?: continue
                    payloads += entry.optJSONArray("locationInfo")?.length()
                        ?: if (entry.optString("payload").isNotEmpty()) 1 else 0
                }
            }
            "len=${json.length} keys=$keys acsnLocations=${locations != null} " +
                "status=${locations?.optString("statusCode")} " +
                "ids=${entries?.length() ?: -1} payloads=$payloads"
        }.getOrElse { "len=${json.length} unreadable: ${it.javaClass.simpleName}" }
    }

    /**
     * Parses `acsnLocations.locationPayload[]` from the response.
     *
     * `statusCode` 0 means "report present"; other values represent per-entry errors and are
     * preserved rather than silently discarded.
     */
    private fun parse(json: String): List<RawLocationReport> {
        if (json.isBlank()) return emptyList()
        return try {
            val root = JSONObject(json)
            // The v2 response puts results under `acsnLocations`, whose `statusCode` is a
            // **String**. Any value other than "200" means the service understood and rejected
            // the request — log it rather than returning a silent "no reports".
            val locations = root.optJSONObject("acsnLocations") ?: run {
                Log.w(TAG, "Response missing acsnLocations: ${json.take(160)}")
                return emptyList()
            }
            val status = locations.optString("statusCode")
            if (status.isNotEmpty() && status != "200") {
                Log.w(TAG, "acsnLocations.statusCode=$status")
                return emptyList()
            }
            val results = locations.optJSONArray("locationPayload") ?: return emptyList()
            buildList {
                // **One entry per identifier, with a list of payloads underneath.**
                // The v2 response looks like:
                //   {"id": "<b64 hashed key>", "locationInfo": ["<b64>", "<b64>", …]}
                // There is no `payload` field here — expecting one yields an empty string
                // and therefore "0 B" to decrypt.
                for (i in 0 until results.length()) {
                    val entry = results.optJSONObject(i) ?: continue
                    val id = entry.optString("id")
                    if (id.isEmpty()) continue

                    val infos = entry.optJSONArray("locationInfo")
                    if (infos != null) {
                        for (index in 0 until infos.length()) {
                            val payload = infos.optString(index)
                            if (payload.isNotEmpty()) {
                                add(
                                    RawLocationReport(
                                        id = id,
                                        publishedAtEpochMs = 0L,
                                        statusCode = 0,
                                        payloadBase64 = payload
                                    )
                                )
                            }
                        }
                    } else {
                        // Legacy single-field format — kept as fallback.
                        val single = entry.optString("payload")
                        if (single.isNotEmpty()) {
                            add(
                                RawLocationReport(
                                    id = id,
                                    publishedAtEpochMs = entry.optLong("datePublished"),
                                    statusCode = entry.optInt("statusCode"),
                                    payloadBase64 = single
                                )
                            )
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Response unreadable", t)
            emptyList()
        }
    }
}
