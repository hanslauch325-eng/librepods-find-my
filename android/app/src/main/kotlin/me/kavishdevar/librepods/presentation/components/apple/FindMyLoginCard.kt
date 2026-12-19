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

package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import org.json.JSONArray
import org.json.JSONObject

/**
 * Der iCloud-Import in drei Schritten: Anmeldung, zweiter Faktor, Escrow-Abruf.
 *
 * <p><b>Hygiene.</b> Passwort, Code und Geraete-Passcode werden nach jedem Aufruf aus dem
 * UI-Zustand geloescht und nie geloggt; die Bridge gibt nur Status und Strukturen zurueck.
 * Ausgegeben wird, was zum Auswaehlen noetig ist (Label, Name, Modell, Serie) und die Form der
 * empfangenen Daten - keine Schluessel, keine Tokens.
 */
@Composable
fun FindMyLoginCard(
    backdrop: Backdrop = rememberLayerBackdrop(),
    /** Wird gerufen, sobald Schluessel in der Ablage liegen - dann geht es zur Karte. */
    onKeysRecovered: () -> Unit = {}
) {
    val context = LocalContext.current
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val vault = remember(context) { FindMyKeyVault(context) }
    val accountVault = remember(context) { FindMyKeyVault.forAccount(context) }
    val scope = rememberCoroutineScope()

    var appleId by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var passcode by remember { mutableStateOf("") }

    var methods by remember { mutableStateOf<List<Triple<Int, String, String?>>>(emptyList()) }
    var selectedMethod by remember { mutableStateOf(0) }
    // **Die Methode, fuer die der Code angefordert wurde** - nicht die markierte. Wer SMS
    // anfordert und danach die Trusted-Device-Zeile antippt, wuerde den Code sonst bei der
    // falschen Methode einreichen, und Apple antwortet mit "weiterhin 2FA".
    var requestedMethod by remember { mutableStateOf<Int?>(null) }
    var authenticated by remember { mutableStateOf(false) }
    var escrowDevices by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var selectedRecord by remember { mutableStateOf<String?>(null) }
    var log by remember { mutableStateOf<List<String>>(emptyList()) }
    val logScroll = rememberScrollState()

    fun add(line: String) {
        log = log + line
    }

    fun run(block: suspend () -> String) {
        scope.launch {
            val text = withContext(Dispatchers.IO) { block() }
            text.lines().filter { it.isNotBlank() }.forEach { add(it) }
        }
    }

    /**
     * Prueft jeden empfangenen Record gegen seinen eigenen Public Key und legt die Schluessel ab.
     *
     * Der Public Key in einem `OwnedBeacons`-Record ist ein unkomprimierter Punkt
     * (`0x04 ‖ X ‖ Y`), und `matchesPublicKey` nimmt nur X - also die 28 Byte ab Offset 1.
     */
    /**
     * Sichert `dsid` + `searchPartyToken` verschluesselt - ohne Werte auszugeben.
     *
     * Wird direkt nach der Anmeldung aufgerufen, nicht erst nach dem Escrow: der Token ist
     * dann schon da, und der Standort-Abruf braucht weder Passcode noch CloudKit.
     */
    suspend fun storeAccount() {
        runCatching {
            val snapshot = importer.accountSnapshot()
            val json = JSONObject(snapshot)
            if (!json.optBoolean("ok") || !json.optBoolean("hasToken")) {
                return@runCatching "kein searchPartyToken im Snapshot"
            }
            accountVault.save(snapshot)
            "gesichert (" + FindMyKeyVault.ACCOUNT_PATH + ")"
        }.onSuccess { add("Konto-Snapshot: $it") }
            .onFailure { add("Konto-Snapshot fehlgeschlagen: " + it.javaClass.simpleName) }
    }

    suspend fun keepBeacons(beacons: JSONArray) {
        // **Feld fuer Feld, nicht `beacons.toString()`.** Android's org.json formatiert je nach
        // Version anders (Escaping, Leerzeichen); der Import ist ein toleranter Scanner, aber
        // die Form soll die sein, die im JVM-Test steht - dann ist sie reproduzierbar.
        val document = buildString {
            append("{\"beacons\":[")
            for (index in 0 until beacons.length()) {
                if (index > 0) append(',')
                val record = beacons.optJSONObject(index) ?: continue
                append('{')
                append("\"identifier\":\"").append(record.optString("identifier")).append("\",")
                for (key in listOf(
                    "privateKey", "sharedSecret", "secondarySharedSecret",
                    "secureLocationsSharedSecret", "pairingDate", "alignmentDate"
                )) {
                    val value = record.optString(key)
                    append('"').append(key).append("\":")
                    if (value.isEmpty() || value == "null") append("null")
                    else append('"').append(value).append('"')
                    append(',')
                }
                append("\"name\":\"").append(record.optString("name")).append("\"}")
            }
            append("]}")
        }
        add("JSON: ${document.length} Zeichen, ${Regex("privateKey").findAll(document).count()} privateKey-Felder")
        val materials = FindMyKeyImport.parse(document)
        add("Import: ${materials.size} Datensatz/Datensaetze mit Schluesselmaterial")

        for (index in 0 until beacons.length()) {
            val record = beacons.optJSONObject(index) ?: continue
            val name = record.optString("name").ifEmpty {
                record.optString("model").ifEmpty { "#" + index }
            }
            val singleDocument = buildString {
                append("{\"beacons\":[{")
                for (key in listOf(
                    "privateKey", "sharedSecret", "secondarySharedSecret",
                    "secureLocationsSharedSecret", "pairingDate", "alignmentDate"
                )) {
                    val value = record.optString(key)
                    append('"').append(key).append("\":")
                    if (value.isEmpty() || value == "null") append("null")
                    else append('"').append(value).append('"')
                    append(',')
                }
                append("\"name\":\"").append(name).append("\"}]}")
            }
            val single = FindMyKeyImport.parse(singleDocument).firstOrNull()
            if (single == null) {
                add("  $name: uebersprungen (privateKey/sharedSecret fehlt)")
                continue
            }
            val encoded = record.optString("publicKey")
            var verified = false
            if (encoded.isNotEmpty()) {
                val raw = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                if (raw.size >= 29) {
                    verified = BeaconRatchet.matchesPublicKey(single, raw.copyOfRange(1, 29))
                }
            }
            val alignment = record.optString("alignmentDate").take(19).ifEmpty { "-" }
            add("  $name: publicKey-Match=${if (verified) "ja" else "nein"}, alignment=$alignment")
        }

        runCatching { vault.save(document) }
            .onSuccess {
                add("verschluesselt abgelegt: " + FindMyKeyVault.RELATIVE_PATH)
                // Ab hier gibt es Schluessel: der Aufrufer wechselt auf die Karte.
                onKeysRecovered()
            }
            .onFailure { add("Ablage fehlgeschlagen: " + it.javaClass.simpleName + ": " + it.message) }

        // **Der Konto-Snapshot gehoert dazu.** Ohne `searchPartyToken` gibt es keinen
        // Standort-Abruf, und ihn spaeter neu zu holen kostet eine Re-Authentifizierung. Der
        // Inhalt enthaelt echte Credentials - er wird gespeichert, nicht ausgegeben.
        runCatching {
            val snapshot = importer.accountSnapshot()
            val json = JSONObject(snapshot)
            if (!json.optBoolean("ok") || !json.optBoolean("hasToken")) {
                return@runCatching "kein Token im Snapshot"
            }
            accountVault.save(snapshot)
            "gesichert (${FindMyKeyVault.ACCOUNT_PATH})"
        }.onSuccess { add("Konto-Snapshot: $it") }
            .onFailure { add("Konto-Snapshot fehlgeschlagen: " + it.javaClass.simpleName) }
    }

    StyledList(
        title = "iCloud-Import (Debug)",
        description = "Meldet sich bei iCloud an, holt den zweiten Faktor und liest den " +
            "BeaconStore ueber den Geraete-Passcode. Gibt nur Strukturen aus, keine Schluessel."
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // ---- Schritt 1 -------------------------------------------------------------
                Text("1 · Anmeldung", style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(
                    value = appleId,
                    onValueChange = { appleId = it },
                    label = { Text("Apple-ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Passwort") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
                StyledButton(
                    onClick = {
                        val id = appleId
                        val secret = password
                        password = ""
                        add("login …")
                        run {
                            val body = importer.login(id, secret)
                            add("-> ${redact(body)}")
                            val json = runCatching { JSONObject(body) }.getOrNull()
                            if (json?.optBoolean("ok") == true) {
                                val status = json.optString("status")
                                authenticated = status == "authenticated"
                                methods = parseMethods(json.optJSONArray("methods"))
                                if (authenticated) {
                                    add("angemeldet. PET: ${json.optJSONObject("pet")}")
                                    add("account-Felder: ${json.optJSONArray("accountFields")}")
                                    storeAccount()
                                }
                            }
                            body
                        }.also { }
                    },
                    backdrop = backdrop,
                    surfaceColor = MaterialTheme.colorScheme.primary,
                    materialButtonStyle = MaterialButtonStyle.Filled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Anmelden",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimary,
                        textAlign = TextAlign.Center
                    )
                }

                // ---- Schritt 2 -------------------------------------------------------------
                if (methods.isNotEmpty()) {
                    Text("2 · Zweiter Faktor", style = MaterialTheme.typography.labelLarge)
                    methods.forEach { (index, type, label) ->
                        StyledButton(
                            onClick = { selectedMethod = index },
                            backdrop = backdrop,
                            materialButtonStyle =
                                if (selectedMethod == index) MaterialButtonStyle.Filled
                                else MaterialButtonStyle.Outlined,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "#$index $type${label?.let { " · $it" } ?: ""}",
                                style = MaterialTheme.typography.labelMedium,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        StyledButton(
                            onClick = {
                                requestedMethod = selectedMethod
                                add("Code anfordern fuer #$selectedMethod …")
                                run { importer.request2fa(selectedMethod) }
                            },
                            backdrop = backdrop,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Code anfordern", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it },
                        label = { Text("6-stelliger Code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    StyledButton(
                        onClick = {
                            val entered = code
                            code = ""
                            val method = requestedMethod ?: selectedMethod
                            add("Code bestaetigen fuer #$method …")
                            run {
                                val body = importer.submit2fa(method, entered)
                                val json = runCatching { JSONObject(body) }.getOrNull()
                                if (json?.optBoolean("ok") == true) {
                                    authenticated = json.optString("status") == "authenticated"
                                    if (authenticated) {
                                        methods = emptyList()
                                        requestedMethod = null
                                        add("angemeldet. PET: ${json.optJSONObject("pet")}")
                                        add("account-Felder: ${json.optJSONArray("accountFields")}")
                                        storeAccount()
                                    } else if (!json.optBoolean("accepted", true)) {
                                        // Kein Fehler, nur ein nicht angenommener Code: neu anfordern.
                                        methods = parseMethods(json.optJSONArray("methods"))
                                        add("Code wurde nicht angenommen.")
                                        add("→ neuen Code fuer #$method anfordern und erneut eingeben")
                                    }
                                }
                                body
                            }
                        },
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Bestaetigen",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // ---- Schritt 3 -------------------------------------------------------------
                if (authenticated) {
                    Text("3 · Escrow und BeaconStore", style = MaterialTheme.typography.labelLarge)
                    StyledButton(
                        onClick = {
                            add("Escrow-Geraete laden …")
                            run {
                                val body = importer.exportBeacons("", null)
                                val json = runCatching { JSONObject(body) }.getOrNull()
                                escrowDevices = parseArray(json?.optJSONArray("escrowDevices"))
                                // Bei genau einem Geraet gleich vorwaehlen - sonst geht
                                // "Beacons abrufen" ohne Record-Id raus und liefert wieder die Liste.
                                if (escrowDevices.size == 1) {
                                    selectedRecord = escrowDevices.first().optString("label")
                                }
                                body
                            }
                        },
                        backdrop = backdrop,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Escrow-Geraete laden", style = MaterialTheme.typography.labelMedium)
                    }

                    escrowDevices.forEach { device ->
                        val label = device.optString("label")
                        StyledButton(
                            onClick = { selectedRecord = label },
                            backdrop = backdrop,
                            materialButtonStyle =
                                if (selectedRecord == label) MaterialButtonStyle.Filled
                                else MaterialButtonStyle.Outlined,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = buildString {
                                    append(device.optString("deviceName", "?"))
                                    append(" · ").append(device.optString("deviceModel", "?"))
                                    device.optString("serial").takeIf { it.isNotEmpty() }
                                        ?.let { append("\n").append(it) }
                                    append("\n").append(label.takeLast(12))
                                },
                                style = MaterialTheme.typography.labelSmall,
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    OutlinedTextField(
                        value = passcode,
                        onValueChange = { passcode = it },
                        label = { Text("Geraete-Passcode (iPhone-PIN)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                    StyledButton(
                        onClick = {
                            val pin = passcode
                            passcode = ""
                            // Ohne Auswahl das erste (einzige) Geraet nehmen, statt die Liste erneut
                            // abzufragen.
                            val record = selectedRecord
                                ?: escrowDevices.firstOrNull()?.optString("label")
                            add("BeaconStore abrufen ${record?.takeLast(10) ?: "(kein Geraet)"} …")
                            run {
                                val body = importer.exportBeacons(pin, record)
                                val json = runCatching { JSONObject(body) }.getOrNull()
                                val beacons = json?.optJSONArray("beacons")
                                if (json?.optBoolean("ok") == true && beacons != null) {
                                    // Der Bericht selbst nennt nur Strukturen; die Schluessel
                                    // wandern in die Ablage, nicht ins Log.
                                    add("BeaconStore: ${beacons.length()} Record(s)")
                                    keepBeacons(beacons)
                                    ""
                                } else {
                                    body
                                }
                            }
                        },
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Beacons abrufen",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                StyledButton(
                    onClick = {
                        add("Sitzung zuruecksetzen …")
                        methods = emptyList()
                        authenticated = false
                        escrowDevices = emptyList()
                        selectedRecord = null
                        run { importer.resetSession() }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Session zuruecksetzen", style = MaterialTheme.typography.labelMedium)
                }

                StyledButton(
                    onClick = {
                        log = emptyList()
                        password = ""
                        code = ""
                        passcode = ""
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Log leeren", style = MaterialTheme.typography.labelSmall)
                }

                SelectionContainer {
                    Text(
                        text = if (log.isEmpty()) "Noch keine Schritte." else log.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                            .padding(8.dp)
                            .verticalScroll(logScroll)
                    )
                }
            }
        }
    }
}

private fun parseMethods(array: JSONArray?): List<Triple<Int, String, String?>> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val item = array.optJSONObject(index) ?: return@mapNotNull null
        Triple(
            item.optInt("index", index),
            item.optString("type", "?"),
            item.optString("label").takeIf { it.isNotEmpty() }
        )
    }
}

private fun parseArray(array: JSONArray?): List<JSONObject> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
}

/**
 * Kuerzt eine Bridge-Antwort fuer das Log.
 *
 * <p>Die Bridge liefert schon keine Geheimnisse; hier wird nur verhindert, dass eine lange
 * Struktur den Bildschirm fuellt.
 */
private fun redact(body: String): String = if (body.length <= 400) body else body.take(400) + " …"
