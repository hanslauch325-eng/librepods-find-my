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
 * Ein Location Report, so wie Apple ihn liefert — noch **verschlüsselt**.
 *
 * Die Koordinaten stecken im [payloadBase64] und lassen sich nur mit dem privaten
 * Beacon-Schlüssel `dᵢ` des passenden Zeitfensters entschlüsseln. Deshalb ist dieser
 * Datentyp bewusst roh: er beweist, dass der Abruf funktioniert, und trennt das Netzwerk-
 * Problem von der Krypto.
 */
data class RawLocationReport(
    val id: String,
    val publishedAtEpochMs: Long,
    val statusCode: Int,
    val payloadBase64: String
)

/**
 * Ergebnis eines Abrufs.
 *
 * @param httpStatus 200 = Token gültig und Anfrage verarbeitet. 401 = Token abgelehnt
 *   (typisch, wenn die Anisette-Machine-ID nicht zur Client-Plattform passt). 0 = die
 *   Anfrage hat das Netzwerk nie erreicht.
 * @param error Nur gesetzt, wenn gar keine Antwort ausgewertet werden konnte.
 */
data class FindMyFetchResult(
    val httpStatus: Int,
    val reports: List<RawLocationReport> = emptyList(),
    val error: String? = null
) {
    val isSuccess: Boolean get() = httpStatus == 200 && error == null
}

/**
 * Ruft Location Reports aus Apples Find-My-Backend ab.
 *
 * Der Ablauf, soweit öffentlich dokumentiert und in OpenHaystack/FindMy.py belegt:
 *
 * ```text
 * POST https://gateway.icloud.com/acsnservice/fetch
 * Authorization: Basic base64("<dsid>:<searchPartyToken>")
 * Body: {"search": [{"startDate": <ms>, "endDate": <ms>,
 *                   "ids": ["<base64(SHA256(publicKey.X||Y))>", …]}]}
 * ```
 *
 * Wichtig: die Hashes entstehen über den **unkomprimierten** Punkt ohne das `04`-Präfix,
 * also 56 Byte X||Y. Der komprimierte Beacon auf der Luft ist 28 Byte — daraus lässt sich
 * der Hash nicht bilden, der volle Punkt ist nötig. Deshalb liefert [BeaconKeySource]
 * `d₀`/`SK₀`, nicht den Beacon.
 *
 * Der Abruf allein genügt nicht: ohne `dᵢ` bleibt der Payload unlesbar. Diese Klasse macht
 * deshalb genau einen Schritt — und meldet ehrlich, was das Backend geantwortet hat.
 */
object FindMyFetcher {

    private const val TAG = "FindMyFetcher"
    private const val ENDPOINT = "https://gateway.icloud.com/acsnservice/fetch"

    /**
     * @param authorizationHeader vollständiger `Authorization`-Wert, also
     *   `Basic <base64(dsid:searchPartyToken)>`. Wird manuell übergeben, solange es keinen
     *   Anisette-Login gibt.
     * @param idHashes je Eintrag ein SHA-256 über `X||Y` des rotierten Public Keys.
     */
    fun fetch(
        authorizationHeader: String,
        idHashes: List<ByteArray>,
        startDateEpochMs: Long,
        endDateEpochMs: Long,
        timeoutMs: Int = 15_000
    ): FindMyFetchResult {
        if (authorizationHeader.isBlank()) {
            return FindMyFetchResult(0, error = "Authorization fehlt")
        }
        if (idHashes.isEmpty()) {
            return FindMyFetchResult(0, error = "keine Hashes übergeben")
        }
        if (idHashes.any { it.size != 32 }) {
            return FindMyFetchResult(0, error = "jeder Find-My-Hash muss 32 Byte lang sein")
        }
        if (startDateEpochMs > endDateEpochMs) {
            return FindMyFetchResult(0, error = "ungültiges Zeitfenster")
        }

        val ids = JSONArray()
        idHashes.forEach { ids.put(Base64.getEncoder().encodeToString(it)) }
        val searchEntry = JSONObject().apply {
            put("startDate", startDateEpochMs)
            put("endDate", endDateEpochMs)
            put("ids", ids)
        }
        val body = JSONObject().put("search", JSONArray().put(searchEntry)).toString()

        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", authorizationHeader)
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()

            if (status !in 200..299) {
                Log.w(TAG, "fetch: HTTP $status – ${text.take(200)}")
                return FindMyFetchResult(status, error = "HTTP $status: ${text.take(200)}")
            }

            FindMyFetchResult(status, reports = parse(text))
        } catch (t: Throwable) {
            Log.e(TAG, "fetch fehlgeschlagen", t)
            FindMyFetchResult(0, error = "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Liest `results[]` aus der Antwort.
     *
     * `statusCode` 0 bedeutet „Report vorhanden"; alles andere sind Fehler pro Eintrag und
     * werden mitgeliefert, statt sie stillschweigend zu verwerfen.
     */
    private fun parse(json: String): List<RawLocationReport> {
        if (json.isBlank()) return emptyList()
        return try {
            val root = JSONObject(json)
            val results = root.optJSONArray("results") ?: return emptyList()
            buildList {
                for (i in 0 until results.length()) {
                    val o = results.optJSONObject(i) ?: continue
                    add(
                        RawLocationReport(
                            id = o.optString("id"),
                            publishedAtEpochMs = o.optLong("datePublished"),
                            statusCode = o.optInt("statusCode"),
                            payloadBase64 = o.optString("payload")
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Antwort nicht lesbar", t)
            emptyList()
        }
    }
}
