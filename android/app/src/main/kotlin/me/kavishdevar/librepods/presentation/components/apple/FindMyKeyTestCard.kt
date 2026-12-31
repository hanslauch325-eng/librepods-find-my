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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.debug.FindMyKeyTester
import me.kavishdevar.librepods.debug.CaseLocationFetcher
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import org.json.JSONObject
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.findmy.FindMyPython
import me.kavishdevar.librepods.findmy.macadi.MacAdiAnisetteTest
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList

/**
 * Debug card for the Find My ratchet.
 *
 * Imports the PC export via copy-paste (JSON/plist, multiple records) and compares the
 * derived keys live against the device's advertisements — in Separated mode via
 * `0x004C`/`12 19`, and in Near-Owner mode via the DULT MAC.
 */
@Composable
fun FindMyKeyTestCard(backdrop: Backdrop = rememberLayerBackdrop()) {
    val context = LocalContext.current
    val tester = remember(context) { FindMyKeyTester(context) }
    val vault = remember(context) { FindMyKeyVault(context) }
    val accountVault = remember(context) { FindMyKeyVault.forAccount(context) }
    val locationVault = remember(context) { FindMyKeyVault.forLocation(context) }
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    // Last found point loaded from the vault — survives app restarts.
    var lastLocation by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(locationVault) {
        lastLocation = withContext(Dispatchers.IO) { readStoredLocation(locationVault) }
    }
    val logLines by tester.log.collectAsState()
    var exportText by remember { mutableStateOf("") }
    val logScroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose { tester.stop() }
    }

    StyledList(
        title = "Find My Key Test (Debug)",
        description = "Pastes the export from the PC tool (d₀, sharedSecret, optional " +
            "secondarySharedSecret/secureLocationsSharedSecret, pairingDate/alignmentDate) and " +
            "verifies the derived keys live against BLE advertisements."
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = exportText,
                    onValueChange = { exportText = it },
                    label = { Text("Paste export (JSON, plist, or log line)") },
                    placeholder = { Text("{ \"privateKey\": \"…\", \"sharedSecret\": \"…\" }") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StyledButton(
                        onClick = { tester.importFrom(exportText) },
                        backdrop = backdrop,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Import",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }

                    StyledButton(
                        onClick = { tester.scanAndCompare() },
                        backdrop = backdrop,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Scan & compare",
                            style = MaterialTheme.typography.labelLarge,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // Keys from the encrypted vault — no password prompt, no re-login to iCloud.
                // This is the normal everyday path for the user.
                StyledButton(
                    onClick = {
                        scope.launch {
                            val report = withContext(Dispatchers.IO) {
                                runCatching {
                                    val payload = vault.load()
                                        ?: return@runCatching "no vault present"
                                    val materials = FindMyKeyImport.parse(payload)
                                    if (materials.isEmpty()) {
                                        "vault present, but no usable record"
                                    } else {
                                        tester.setMaterials(materials)
                                        "loaded from vault: ${materials.size} record(s) " +
                                            "(${FindMyKeyVault.RELATIVE_PATH})"
                                    }
                                }.getOrElse { "ERROR: ${it.javaClass.simpleName}: ${it.message}" }
                            }
                            tester.appendReport("Keys from vault", report)
                        }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Load keys from vault",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                // Last found location — without fetching, directly from the vault.
                Text(
                    text = lastLocation ?: "No location saved yet.",
                    style = MaterialTheme.typography.bodyMedium
                )

                // Location from Apple's network. Two windows because a narrow window can
                // legitimately be empty while the case is near the user's own iPhone.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    listOf(24L to "24 h", 168L to "7 d").forEach { (hours, label) ->
                        StyledButton(
                            onClick = {
                                tester.appendReport("Fetching location ($label)…", "")
                                scope.launch {
                                    runCatching {
                                        CaseLocationFetcher(
                                            context,
                                            vault,
                                            accountVault,
                                            locationVault,
                                            FindMyPython.anisette(),
                                            // 401 does not necessarily mean "sign in again":
                                            // as long as the session is alive, it refreshes itself.
                                            refreshToken = {
                                                val body = importer.refreshTokens()
                                                val json = runCatching { JSONObject(body) }.getOrNull()
                                                if (json?.optBoolean("ok") == true &&
                                                    json.optBoolean("hasToken")
                                                ) {
                                                    accountVault.save(body)
                                                    body
                                                } else {
                                                    tester.appendReport(
                                                        "Token refresh",
                                                        json?.optString("message")
                                                            ?: "not possible"
                                                    )
                                                    null
                                                }
                                            }
                                        ).run(hours) { line ->
                                            tester.appendReport("Location $label", line)
                                        }
                                        withContext(Dispatchers.IO) {
                                            readStoredLocation(locationVault)
                                        }
                                    }.onSuccess { newest ->
                                        if (newest != null) lastLocation = newest
                                    }.onFailure {
                                        tester.appendReport(
                                            "Location $label",
                                            "ERROR: ${it.javaClass.simpleName}: ${it.message}"
                                        )
                                    }
                                }
                            },
                            backdrop = backdrop,
                            surfaceColor = MaterialTheme.colorScheme.secondaryContainer,
                            materialButtonStyle = MaterialButtonStyle.Filled,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Case location\n$label",
                                style = MaterialTheme.typography.labelMedium,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                // The emulated Mac: four proofs without Apple ID login. Blocks for 10-30 s
                // the first time (CoreADI download, provisioning, first Unicorn run).
                StyledButton(
                    onClick = {
                        tester.appendReport("Anisette test (:macadi) started…", "")
                        scope.launch {
                            val report = withContext(Dispatchers.IO) {
                                runCatching {
                                    MacAdiAnisetteTest.run(context) +
                                        "4) Bridge (bridge_selftest)\n" +
                                        FindMyPython.runSmokeTest(context)
                                }.getOrElse {
                                    "ERROR: ${it.javaClass.simpleName}: ${it.message}"
                                }
                            }
                            tester.appendReport("Anisette test (:macadi)", report)
                        }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Anisette Test (:macadi)",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                // CPython smoke test: verifies on-device that CPython and all native
                // wheels load. Startup blocks (extracting assets), so run on IO.
                StyledButton(
                    onClick = {
                        tester.appendReport("Python smoke test started…", "")
                        scope.launch {
                            val report = withContext(Dispatchers.IO) {
                                runCatching { FindMyPython.runSmokeTest(context) }
                                    .getOrElse {
                                        "ERROR starting Python: ${it.javaClass.simpleName}: ${it.message}"
                                    }
                            }
                            tester.appendReport("Python smoke test", report)
                        }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Python Smoke Test",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    StyledButton(onClick = { tester.clear() }, backdrop = backdrop) {
                        Text(text = "Clear log", style = MaterialTheme.typography.labelSmall)
                    }
                }

                val logText = if (logLines.isEmpty()) {
                    "No logs yet. Import first, then scan."
                } else {
                    logLines.joinToString("\n")
                }

                SelectionContainer {
                    Text(
                        text = logText,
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

/**
 * Reads the last saved location from the vault — as a formatted line for the card.
 *
 * The point thus survives restarts without needing to refetch; a fetch with no third-party
 * sighting keeps the old entry instead of clearing it.
 */
private fun readStoredLocation(vault: FindMyKeyVault): String? {
    val payload = vault.load() ?: return null
    val json = runCatching { JSONObject(payload) }.getOrNull() ?: return null
    val reports = json.optJSONArray("reports") ?: return null
    val newest = reports.optJSONObject(0) ?: return null

    val publishedAt = newest.optLong("publishedAt")
    val source = newest.optString("source")
    val fetchedAt = json.optLong("fetchedAt")

    return buildString {
        append("%.6f, %.6f".format(Locale.US, newest.optDouble("latitude"), newest.optDouble("longitude")))
        append(" · ±").append(newest.optInt("accuracy")).append(" m")
        append(" · confidence ").append(newest.optInt("confidence"))
        if (source.isNotEmpty()) append(" · ").append(source)
        append('\n').append(relativeTime(publishedAt))
        if (fetchedAt > 0) append(" · saved ").append(STAMP.format(Date(fetchedAt)))
        append(" · ").append(reports.length()).append(" point(s)")
    }
}

private val STAMP = SimpleDateFormat("dd.MM. HH:mm", Locale.US)

private fun relativeTime(epochMs: Long): String {
    val minutes = (System.currentTimeMillis() - epochMs) / 60_000
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 48 * 60 -> "${minutes / 60} h ago"
        else -> "${minutes / (24 * 60)} days ago"
    }
}
