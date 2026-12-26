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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.FindMyAccountManager
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Three-step iCloud Find My sign-in & BeaconStore key recovery flow:
 * 1. Apple Account sign-in
 * 2. Two-factor authentication (2FA)
 * 3. iCloud Escrow device passcode recovery for BeaconStore keys
 *
 * Passwords, 2FA codes, and device passcodes are cleared immediately after submission
 * and never written to logs.
 */
@Composable
fun FindMyLoginCard(
    backdrop: Backdrop = rememberLayerBackdrop(),
    onKeysRecovered: () -> Unit = {}
) {
    val context = LocalContext.current
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()
    val debugMode = LocalDebugMode.current
    val isGlass = LocalDesign.current.system == DesignSystem.Apple

    var appleId by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var passcode by remember { mutableStateOf("") }

    var methods by remember { mutableStateOf<List<Triple<Int, String, String?>>>(emptyList()) }
    var selectedMethod by remember { mutableStateOf(0) }
    var requestedMethod by remember { mutableStateOf<Int?>(null) }
    var authenticated by remember { mutableStateOf(false) }
    var escrowDevices by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var selectedRecord by remember { mutableStateOf<String?>(null) }

    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    var log by remember { mutableStateOf<List<String>>(emptyList()) }
    val logScroll = rememberScrollState()

    fun addLog(line: String) {
        log = log + line
    }

    fun setStatus(msg: String, isError: Boolean = false) {
        statusMessage = msg
        statusIsError = isError
    }

    fun runStep(block: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                block()
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                setStatus(msg, isError = true)
                addLog("Error: $msg")
            } finally {
                busy = false
            }
        }
    }

    StyledList(
        title = "Sign in with iCloud",
        description = "Sign in with your Apple Account to recover your AirPods Find My keys from iCloud Escrow. Credentials are never stored in plain text.",
        surfaceColor = if (isGlass) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (isGlass) Color.Transparent
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = if (statusIsError) Color.White
                        else MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (statusIsError) Color(0xFFB3261E)
                                else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }

                // ---- Step 1: Apple Account Sign-In ----
                Text(
                    text = "1 · Apple Account",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                OutlinedTextField(
                    value = appleId,
                    onValueChange = { appleId = it },
                    label = { Text("Apple Account (Email)") },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
                StyledButton(
                    onClick = {
                        val id = appleId.trim().lowercase(java.util.Locale.ROOT)
                        val secret = password
                        if (id.isEmpty() || secret.isEmpty()) {
                            setStatus("Please enter your Apple Account and password.", isError = true)
                            return@StyledButton
                        }
                        password = ""
                        setStatus("Signing in with Apple Account…")
                        addLog("Signing in…")
                        runStep {
                            val body = withContext(Dispatchers.IO) { importer.login(id, secret) }
                            addLog("-> ${redact(body)}")
                            val json = runCatching { JSONObject(body) }.getOrNull()
                            android.util.Log.w(
                                "FindMyLogin",
                                "login ok=${json?.optBoolean("ok")} status=${json?.optString("status")} code=${json?.optString("code")} msg=${json?.optString("message")}"
                            )
                            if (json?.optBoolean("ok") == true) {
                                val status = json.optString("status")
                                authenticated = status == "authenticated"
                                methods = parseMethods(json.optJSONArray("methods"))
                                selectedMethod = methods.firstOrNull()?.first ?: 0
                                if (authenticated) {
                                    setStatus("Signed in. Load your Escrow device below to recover Find My keys.")
                                    FindMyAccountManager.saveAccountSnapshot(context, importer)
                                        .onSuccess { addLog("Account snapshot: $it") }
                                        .onFailure { addLog("Account snapshot failed: ${it.message}") }
                                } else if (methods.isNotEmpty()) {
                                    setStatus("Two-factor authentication required. Select a method and request a code.")
                                } else {
                                    setStatus("Sign-in status: $status")
                                }
                            } else {
                                val rawErr = json?.optString("message").orEmpty().ifBlank { "Sign-in failed." }
                                val formatted = if (rawErr.contains("ec=-20970") && rawErr.contains("beforePassword=True")) {
                                    "$rawErr\n\nTip: Apple rejected the account lookup before checking your password. Make sure you entered your primary Apple Account email (try typing it manually without Autofill) and verify your account is active at account.apple.com."
                                } else {
                                    rawErr
                                }
                                setStatus(formatted, isError = true)
                            }
                        }
                    },
                    enabled = !busy,
                    backdrop = backdrop,
                    surfaceColor = MaterialTheme.colorScheme.primary,
                    materialButtonStyle = MaterialButtonStyle.Filled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (busy) "Working…" else "Sign In",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimary,
                        textAlign = TextAlign.Center
                    )
                }

                // ---- Step 2: Two-Factor Authentication ----
                if (methods.isNotEmpty()) {
                    Text(
                        text = "2 · Two-Factor Authentication",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    methods.forEach { (index, type, label) ->
                        StyledButton(
                            onClick = { selectedMethod = index },
                            enabled = !busy,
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
                                setStatus("Requesting verification code…")
                                addLog("Requesting 2FA code for #$selectedMethod…")
                                runStep {
                                    val body = withContext(Dispatchers.IO) { importer.request2fa(selectedMethod) }
                                    addLog(body)
                                    val json = runCatching { JSONObject(body) }.getOrNull()
                                    if (json?.optBoolean("ok") == true) {
                                        setStatus("Verification code sent. Enter the 6-digit code below.")
                                    } else {
                                        setStatus(
                                            json?.optString("message").orEmpty().ifBlank { "Failed to request code." },
                                            isError = true
                                        )
                                    }
                                }
                            },
                            enabled = !busy,
                            backdrop = backdrop,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Request Code", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it },
                        label = { Text("6-Digit Verification Code") },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    StyledButton(
                        onClick = {
                            val entered = code.trim()
                            if (entered.isEmpty()) {
                                setStatus("Please enter the 6-digit verification code.", isError = true)
                                return@StyledButton
                            }
                            code = ""
                            val method = requestedMethod ?: selectedMethod
                            setStatus("Verifying code…")
                            addLog("Submitting 2FA code for #$method…")
                            runStep {
                                val body = withContext(Dispatchers.IO) { importer.submit2fa(method, entered) }
                                addLog(redact(body))
                                val json = runCatching { JSONObject(body) }.getOrNull()
                                if (json?.optBoolean("ok") == true) {
                                    authenticated = json.optString("status") == "authenticated"
                                    if (authenticated) {
                                        methods = emptyList()
                                        requestedMethod = null
                                        setStatus("Two-factor authentication verified. Load your Escrow device below.")
                                        FindMyAccountManager.saveAccountSnapshot(context, importer)
                                            .onSuccess { addLog("Account snapshot: $it") }
                                            .onFailure { addLog("Account snapshot failed: ${it.message}") }
                                    } else if (!json.optBoolean("accepted", true)) {
                                        methods = parseMethods(json.optJSONArray("methods"))
                                        setStatus("Verification code was not accepted. Request a new code and try again.", isError = true)
                                    }
                                } else {
                                    setStatus(
                                        json?.optString("message").orEmpty().ifBlank { "Code verification failed." },
                                        isError = true
                                    )
                                }
                            }
                        },
                        enabled = !busy,
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (busy) "Verifying…" else "Verify Code",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // ---- Step 3: Escrow & BeaconStore Key Recovery ----
                if (authenticated) {
                    Text(
                        text = "3 · Recover Find My Keys (Escrow)",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    StyledButton(
                        onClick = {
                            setStatus("Loading iCloud Escrow devices…")
                            addLog("Loading Escrow devices…")
                            runStep {
                                val body = withContext(Dispatchers.IO) { importer.exportBeacons("", null) }
                                addLog(redact(body))
                                val json = runCatching { JSONObject(body) }.getOrNull()
                                escrowDevices = parseArray(json?.optJSONArray("escrowDevices"))
                                if (escrowDevices.size == 1) {
                                    selectedRecord = escrowDevices.first().optString("label")
                                }
                                if (escrowDevices.isNotEmpty()) {
                                    setStatus("Found ${escrowDevices.size} Escrow device(s). Select one and enter its passcode.")
                                } else {
                                    setStatus(
                                        json?.optString("message").orEmpty().ifBlank { "No Escrow devices returned." },
                                        isError = true
                                    )
                                }
                            }
                        },
                        enabled = !busy,
                        backdrop = backdrop,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Load Escrow Devices", style = MaterialTheme.typography.labelMedium)
                    }

                    escrowDevices.forEach { device ->
                        val label = device.optString("label")
                        StyledButton(
                            onClick = { selectedRecord = label },
                            enabled = !busy,
                            backdrop = backdrop,
                            materialButtonStyle =
                                if (selectedRecord == label) MaterialButtonStyle.Filled
                                else MaterialButtonStyle.Outlined,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = buildString {
                                    append(device.optString("deviceName", "Apple Device"))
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
                        label = { Text("Device Passcode (iPhone PIN)") },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                    StyledButton(
                        onClick = {
                            val pin = passcode.trim()
                            if (pin.isEmpty()) {
                                setStatus("Please enter your device passcode.", isError = true)
                                return@StyledButton
                            }
                            passcode = ""
                            val record = selectedRecord
                                ?: escrowDevices.firstOrNull()?.optString("label")
                            setStatus("Recovering Find My keys from iCloud…")
                            addLog("Recovering BeaconStore for ${record?.takeLast(10) ?: "(default)"}…")
                            runStep {
                                val body = withContext(Dispatchers.IO) { importer.exportBeacons(pin, record) }
                                val json = runCatching { JSONObject(body) }.getOrNull()
                                val beacons = json?.optJSONArray("beacons")
                                if (json?.optBoolean("ok") == true && beacons != null) {
                                    addLog("BeaconStore: ${beacons.length()} record(s)")
                                    val result = FindMyAccountManager.saveRecoveredBeacons(context, importer, beacons)
                                    result.logs.forEach { addLog(it) }
                                    if (result.savedKeys) {
                                        setStatus("Recovered ${result.recordCount} Find My key record(s).")
                                        onKeysRecovered()
                                    } else {
                                        setStatus(result.error ?: "Failed to save recovered keys.", isError = true)
                                    }
                                } else {
                                    addLog(redact(body))
                                    setStatus(
                                        json?.optString("message").orEmpty().ifBlank { "Key recovery failed. Check your passcode and try again." },
                                        isError = true
                                    )
                                }
                            }
                        },
                        enabled = !busy,
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (busy) "Recovering Keys…" else "Recover Find My Keys",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                StyledButton(
                    onClick = {
                        methods = emptyList()
                        authenticated = false
                        escrowDevices = emptyList()
                        selectedRecord = null
                        requestedMethod = null
                        password = ""
                        code = ""
                        passcode = ""
                        setStatus("Session reset. You can sign in again.")
                        addLog("Resetting session…")
                        runStep {
                            val body = withContext(Dispatchers.IO) { importer.resetSession() }
                            addLog(body)
                        }
                    },
                    enabled = !busy,
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Reset Session", style = MaterialTheme.typography.labelMedium)
                }

                if (debugMode) {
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
                        Text("Clear Debug Log", style = MaterialTheme.typography.labelSmall)
                    }

                    SelectionContainer {
                        Text(
                            text = if (log.isEmpty()) "No steps run yet." else log.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp)
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                .padding(8.dp)
                                .verticalScroll(logScroll)
                        )
                    }
                }
            }
        }
    }
}

internal fun parseMethods(array: JSONArray?): List<Triple<Int, String, String?>> {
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

internal fun parseArray(array: JSONArray?): List<JSONObject> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
}

private fun redact(body: String): String = if (body.length <= 400) body else body.take(400) + " …"
