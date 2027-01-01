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

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.BasicComponentDefaults
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import io.github.suqi8.coui.kmp.basic.ProgressIndicatorDefaults
import io.github.suqi8.coui.kmp.basic.Slider
import io.github.suqi8.coui.kmp.basic.Switch
import io.github.suqi8.coui.kmp.basic.TagView
import io.github.suqi8.coui.kmp.basic.TagViewDefaults
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextField
import io.github.suqi8.coui.kmp.basic.TextFieldMode
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.basic.Close
import io.github.suqi8.coui.kmp.icon.extended.Back
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.SliderPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.R as coreR
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.debug.FindMyAutoRefresh
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.FindMyRefreshResult
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.BudSoundPlayer
import me.kavishdevar.librepods.findmy.BudSoundTarget
import me.kavishdevar.librepods.findmy.CaseSoundMode
import me.kavishdevar.librepods.findmy.CaseSoundPhase
import me.kavishdevar.librepods.findmy.CaseSoundPlayer
import me.kavishdevar.librepods.findmy.FindMyAccountManager
import me.kavishdevar.librepods.findmy.FindMyAccountSummary
import me.kavishdevar.librepods.findmy.NearbyFinder
import me.kavishdevar.librepods.findmy.NearbyProximityLevel
import me.kavishdevar.librepods.findmy.NearbyTargetKind
import me.kavishdevar.librepods.findmy.NearbyTargetReading
import me.kavishdevar.librepods.findmy.lookUpAddress
import me.kavishdevar.librepods.presentation.activities.CouiCardSection
import me.kavishdevar.librepods.presentation.activities.CouiPage
import me.kavishdevar.librepods.presentation.activities.CouiTopBarStyle
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.util.Locale

/** COUI 17 styled Find My gateway used by ColorOS fallback and native ColorOS iCloud sign-in. */
@Composable
fun ColorOsFindMyGateway(onClose: () -> Unit) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }
    var hasKeys by remember { mutableStateOf(keys.exists()) }
    var openNearbyWithoutIcloud by remember { mutableStateOf(false) }

    if (hasKeys) {
        ColorOsFindMyMapScreen(
            onClose = onClose,
            onNeedsLogin = { hasKeys = false }
        )
        return
    }

    if (openNearbyWithoutIcloud) {
        BackHandler { openNearbyWithoutIcloud = false }
        val caseBmp = remember(context) {
            runCatching { BitmapFactory.decodeResource(context.resources, coreR.drawable.img_airpods_pro_3_case) }.getOrNull()
        }
        val budsBmp = remember(context) {
            runCatching { BitmapFactory.decodeResource(context.resources, coreR.drawable.img_airpods_pro_3_buds) }.getOrNull()
        }
        val leftBmp = remember(budsBmp) {
            budsBmp?.let { runCatching { Bitmap.createBitmap(it, 0, 0, it.width / 2, it.height) }.getOrNull() }
        }
        val rightBmp = remember(budsBmp) {
            budsBmp?.let { runCatching { Bitmap.createBitmap(it, it.width / 2, 0, it.width - it.width / 2, it.height) }.getOrNull() }
        }
        ColorOsFindMyNearbyScreen(
            initialTarget = NearbyTargetKind.CASE,
            caseBmp = caseBmp,
            leftBmp = leftBmp,
            rightBmp = rightBmp,
            onClose = { openNearbyWithoutIcloud = false }
        )
        return
    }

    ColorOsFindMyLoginScreen(
        onBack = onClose,
        onKeysRecovered = { hasKeys = true },
        onOpenNearbyWithoutIcloud = { openNearbyWithoutIcloud = true }
    )
}

@Composable
private fun ColorOsFindMyLoginScreen(
    onBack: () -> Unit,
    onKeysRecovered: () -> Unit,
    onOpenNearbyWithoutIcloud: () -> Unit
) {
    val context = LocalContext.current
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme
    val debugMode = LocalDebugMode.current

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

    val step = when {
        authenticated -> 3
        methods.isNotEmpty() -> 2
        else -> 1
    }
    val stepProgress by animateFloatAsState(
        targetValue = step / 3f,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "couiLoginStepProgress"
    )

    suspend fun loadEscrowDevices() {
        setStatus(context.getString(R.string.find_my_login_loading_devices))
        addLog("Loading Escrow devices…")
        val body = withContext(Dispatchers.IO) { importer.exportBeacons("", null) }
        addLog(body.take(400))
        val json = runCatching { JSONObject(body) }.getOrNull()
        escrowDevices = parseArray(json?.optJSONArray("escrowDevices"))
        if (escrowDevices.isNotEmpty()) {
            selectedRecord = escrowDevices.first().optString("label").takeIf { it.isNotBlank() }
            statusMessage = null
            statusIsError = false
        } else {
            setStatus(
                json?.optString("message").orEmpty()
                    .ifBlank { context.getString(R.string.find_my_login_no_devices) },
                isError = true
            )
        }
    }

    suspend fun onAuthenticated() {
        authenticated = true
        methods = emptyList()
        requestedMethod = null
        FindMyAccountManager.saveAccountSnapshot(context, importer)
            .onSuccess { addLog("Account snapshot: $it") }
            .onFailure { addLog("Account snapshot failed: ${it.message}") }
        loadEscrowDevices()
    }

    fun submit2faCode(entered: String) {
        val method = requestedMethod ?: selectedMethod
        setStatus(context.getString(R.string.find_my_login_verifying))
        addLog("Submitting 2FA code for #$method…")
        runStep {
            val body = withContext(Dispatchers.IO) { importer.submit2fa(method, entered) }
            addLog(body.take(400))
            val json = runCatching { JSONObject(body) }.getOrNull()
            when {
                json?.optBoolean("ok") != true -> setStatus(
                    json?.optString("message").orEmpty()
                        .ifBlank { context.getString(R.string.find_my_login_code_failed) },
                    isError = true
                )
                json.optString("status") == "authenticated" -> onAuthenticated()
                else -> {
                    parseMethods(json.optJSONArray("methods")).takeIf { it.isNotEmpty() }?.let { methods = it }
                    setStatus(context.getString(R.string.find_my_login_code_rejected), isError = true)
                }
            }
        }
    }

    CouiPage(
        title = "Find My",
        onBack = { if (!busy) onBack() },
        topBarStyle = CouiTopBarStyle.Large
    ) {
        // Quick Find Nearby card (no iCloud needed)
        item(key = "nearby_no_icloud_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 14.dp)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Find Nearby without iCloud",
                        style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.labelPrimary
                    )
                    Text(
                        text = "Locate your earbuds and open Charging Case using local Bluetooth signal strength (RSSI) and play Bud sounds without signing in to iCloud.",
                        style = COUITheme.textStyles.bodyS,
                        color = colors.labelSecondary
                    )
                    Button(
                        onClick = onOpenNearbyWithoutIcloud,
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Open Find Nearby",
                            color = colors.onPrimary
                        )
                    }
                }
            }
        }

        // Section label matching FindMyLoginCard
        item(key = "login_section_header") {
            Text(
                text = stringResource(R.string.find_my_login_title),
                style = COUITheme.textStyles.bodyS.copy(fontWeight = FontWeight.Medium),
                color = colors.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(top = 4.dp, bottom = 8.dp)
            )
        }

        // Unified COUI 17 3-Step Wizard Card
        item(key = "coui_login_wizard_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 10.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Step header + COUI progress indicator
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.find_my_login_step, step, 3),
                            style = COUITheme.textStyles.bodyS.copy(fontWeight = FontWeight.Medium),
                            color = colors.primary
                        )
                        LinearProgressIndicator(
                            progress = stepProgress,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = stringResource(
                                when (step) {
                                    1 -> R.string.find_my_login_account_title
                                    2 -> R.string.find_my_login_2fa_title
                                    else -> R.string.find_my_login_recover_title
                                }
                            ),
                            style = COUITheme.textStyles.headlineXS,
                            color = colors.labelPrimary
                        )
                        Text(
                            text = stringResource(
                                when (step) {
                                    1 -> R.string.find_my_login_account_description
                                    2 -> R.string.find_my_login_2fa_description
                                    else -> R.string.find_my_login_recover_description
                                }
                            ),
                            style = COUITheme.textStyles.bodyS,
                            color = colors.labelSecondary
                        )
                    }

                    // Inline status / error pill banner
                    statusMessage?.let { msg ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (statusIsError) Color(0xFFB3261E)
                                    else colors.container4
                                )
                                .padding(horizontal = 14.dp, vertical = 11.dp)
                        ) {
                            Text(
                                text = msg,
                                style = COUITheme.textStyles.bodyS,
                                color = if (statusIsError) Color.White else colors.labelPrimary
                            )
                        }
                    }

                    // Active step body
                    when (step) {
                        1 -> {
                            val canSignIn = !busy && appleId.isNotBlank() && password.isNotEmpty()
                            TextField(
                                value = appleId,
                                onValueChange = { appleId = it },
                                label = stringResource(R.string.find_my_login_account_field),
                                singleLine = true,
                                enabled = !busy,
                                showClearButton = true,
                                backgroundMode = TextFieldMode.Rectangle,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                modifier = Modifier.fillMaxWidth()
                            )
                            TextField(
                                value = password,
                                onValueChange = { password = it },
                                label = stringResource(R.string.find_my_login_password_field),
                                singleLine = true,
                                enabled = !busy,
                                showPasswordToggle = true,
                                initialPasswordVisible = false,
                                backgroundMode = TextFieldMode.Rectangle,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    val id = appleId.trim().lowercase(Locale.ROOT)
                                    val secret = password
                                    if (id.isEmpty() || secret.isEmpty()) return@Button
                                    password = ""
                                    setStatus(context.getString(R.string.find_my_login_signing_in))
                                    addLog("Signing in…")
                                    runStep {
                                        val body = withContext(Dispatchers.IO) { importer.login(id, secret) }
                                        addLog("-> ${body.take(400)}")
                                        val json = runCatching { JSONObject(body) }.getOrNull()
                                        android.util.Log.w(
                                            "FindMyLogin",
                                            "login ok=${json?.optBoolean("ok")} status=${json?.optString("status")} code=${json?.optString("code")} msg=${json?.optString("message")}"
                                        )
                                        if (json?.optBoolean("ok") == true) {
                                            val status = json.optString("status")
                                            methods = parseMethods(json.optJSONArray("methods"))
                                            selectedMethod = methods.firstOrNull()?.first ?: 0
                                            when {
                                                status == "authenticated" -> onAuthenticated()
                                                methods.isNotEmpty() -> {
                                                    statusMessage = null
                                                    statusIsError = false
                                                }
                                                else -> setStatus(
                                                    context.getString(R.string.find_my_login_unexpected_status, status),
                                                    isError = true
                                                )
                                            }
                                        } else {
                                            val rawErr = json?.optString("message").orEmpty()
                                                .ifBlank { context.getString(R.string.find_my_login_failed) }
                                            val formatted = if (rawErr.contains("ec=-20970") && rawErr.contains("beforePassword=True")) {
                                                context.getString(R.string.find_my_login_account_rejected) + "\n\n" + rawErr
                                            } else {
                                                rawErr
                                            }
                                            setStatus(formatted, isError = true)
                                        }
                                    }
                                },
                                enabled = canSignIn,
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = stringResource(R.string.find_my_login_sign_in),
                                    color = colors.onPrimary
                                )
                            }
                        }

                        2 -> {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                methods.forEach { (index, type, label) ->
                                    val methodName = when {
                                        type.contains("sms", ignoreCase = true) ->
                                            stringResource(R.string.find_my_login_method_sms)
                                        type.contains("trusted", ignoreCase = true) ->
                                            stringResource(R.string.find_my_login_method_trusted_device)
                                        else -> type
                                    }
                                    BasicComponent(
                                        title = methodName,
                                        summary = label,
                                        selected = selectedMethod == index,
                                        enabled = !busy,
                                        onClick = { selectedMethod = index }
                                    )
                                }
                            }
                            Button(
                                onClick = {
                                    requestedMethod = selectedMethod
                                    setStatus(context.getString(R.string.find_my_login_requesting_code))
                                    addLog("Requesting 2FA code for #$selectedMethod…")
                                    runStep {
                                        val body = withContext(Dispatchers.IO) { importer.request2fa(selectedMethod) }
                                        addLog(body)
                                        val json = runCatching { JSONObject(body) }.getOrNull()
                                        if (json?.optBoolean("ok") == true) {
                                            statusMessage = null
                                            statusIsError = false
                                        } else {
                                            setStatus(
                                                json?.optString("message").orEmpty()
                                                    .ifBlank { context.getString(R.string.find_my_login_code_request_failed) },
                                                isError = true
                                            )
                                        }
                                    }
                                },
                                enabled = !busy,
                                colors = ButtonDefaults.buttonColors(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = stringResource(
                                        if (requestedMethod != null) R.string.find_my_login_resend_code
                                        else R.string.find_my_login_send_code
                                    ),
                                    color = colors.labelPrimary
                                )
                            }
                            TextField(
                                value = code,
                                onValueChange = { input ->
                                    val digits = input.filter(Char::isDigit).take(6)
                                    code = digits
                                    if (digits.length == 6 && !busy) {
                                        code = ""
                                        submit2faCode(digits)
                                    }
                                },
                                label = stringResource(R.string.find_my_login_code_field),
                                singleLine = true,
                                enabled = !busy,
                                showClearButton = true,
                                backgroundMode = TextFieldMode.Rectangle,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = stringResource(R.string.find_my_login_code_hint),
                                style = COUITheme.textStyles.bodyXS,
                                color = colors.labelSecondary
                            )
                        }

                        else -> {
                            val fallbackName = stringResource(R.string.find_my_login_apple_device)
                            if (escrowDevices.isEmpty()) {
                                if (!busy) {
                                    Button(
                                        onClick = { runStep { loadEscrowDevices() } },
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = stringResource(R.string.find_my_login_retry_devices),
                                            color = colors.onPrimary
                                        )
                                    }
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    escrowDevices.forEach { device ->
                                        val label = device.optString("label")
                                        val title = device.optString("deviceName").ifBlank { fallbackName }
                                        val summary = listOf(
                                            device.optString("deviceModel"),
                                            device.optString("serial")
                                        ).filter { it.isNotBlank() }
                                            .joinToString(" · ")
                                            .ifBlank { label.takeLast(12) }
                                        BasicComponent(
                                            title = title,
                                            summary = summary,
                                            selected = selectedRecord == label,
                                            enabled = !busy,
                                            onClick = { selectedRecord = label }
                                        )
                                    }
                                }
                                val selectedName = escrowDevices
                                    .firstOrNull { it.optString("label") == selectedRecord }
                                    ?.optString("deviceName").orEmpty().ifBlank { fallbackName }
                                val canRecover = !busy && passcode.isNotBlank()
                                TextField(
                                    value = passcode,
                                    onValueChange = { passcode = it },
                                    label = stringResource(R.string.find_my_login_passcode_field, selectedName),
                                    singleLine = true,
                                    enabled = !busy,
                                    showPasswordToggle = true,
                                    initialPasswordVisible = false,
                                    backgroundMode = TextFieldMode.Rectangle,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    onClick = {
                                        val pin = passcode.trim()
                                        if (pin.isEmpty()) return@Button
                                        passcode = ""
                                        setStatus(context.getString(R.string.find_my_login_recovering))
                                        runStep {
                                            val record = selectedRecord?.takeIf { it.isNotBlank() }
                                                ?: escrowDevices.firstOrNull()?.optString("label")?.takeIf { it.isNotBlank() }
                                            addLog("Recovering BeaconStore for ${record?.takeLast(10) ?: "(default)"}…")
                                            val body = withContext(Dispatchers.IO) { importer.exportBeacons(pin, record) }
                                            val json = runCatching { JSONObject(body) }.getOrNull()
                                            val beacons = json?.optJSONArray("beacons")
                                            if (json?.optBoolean("ok") == true && beacons != null) {
                                                addLog("BeaconStore: ${beacons.length()} record(s)")
                                                val result = FindMyAccountManager.saveRecoveredBeacons(context, importer, beacons)
                                                result.logs.forEach { addLog(it) }
                                                if (result.savedKeys) {
                                                    statusMessage = null
                                                    statusIsError = false
                                                    onKeysRecovered()
                                                } else {
                                                    setStatus(
                                                        result.error ?: context.getString(R.string.find_my_login_save_failed),
                                                        isError = true
                                                    )
                                                }
                                            } else {
                                                addLog(body.take(400))
                                                setStatus(
                                                    json?.optString("message").orEmpty()
                                                        .ifBlank { context.getString(R.string.find_my_login_recover_failed) },
                                                    isError = true
                                                )
                                            }
                                        }
                                    },
                                    enabled = canRecover,
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = stringResource(R.string.find_my_login_recover),
                                        color = colors.onPrimary
                                    )
                                }
                            }
                        }
                    }

                    // Clean "Start over" button shown on Step 2 and Step 3
                    if (step > 1) {
                        Button(
                            onClick = {
                                methods = emptyList()
                                authenticated = false
                                escrowDevices = emptyList()
                                selectedRecord = null
                                requestedMethod = null
                                password = ""
                                code = ""
                                passcode = ""
                                statusMessage = null
                                statusIsError = false
                                addLog("Resetting session…")
                                runStep {
                                    val body = withContext(Dispatchers.IO) { importer.resetSession() }
                                    addLog(body)
                                }
                            },
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.find_my_login_start_over),
                                color = colors.labelPrimary
                            )
                        }
                    }
                }
            }
        }

        // Privacy footnote matching FindMyLoginCard
        item(key = "login_privacy_footer") {
            Text(
                text = stringResource(R.string.find_my_login_privacy),
                style = COUITheme.textStyles.bodyXS,
                color = colors.labelSecondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 16.dp)
            )
        }

        if (debugMode) {
            item(key = "login_debug_log") {
                val logScroll = rememberScrollState()
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Debug Log",
                                style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.labelPrimary
                            )
                            Button(
                                onClick = { log = emptyList() },
                                minWidth = ButtonDefaults.MinWidthSmall,
                                minHeight = ButtonDefaults.MinHeightSmall,
                                insideMargin = ButtonDefaults.InsideMarginSmall,
                                colors = ButtonDefaults.buttonColors()
                            ) {
                                Text("Clear", style = ButtonDefaults.textStyleSmall(), color = colors.labelPrimary)
                            }
                        }
                        SelectionContainer {
                            Text(
                                text = if (log.isEmpty()) "No steps run yet." else log.joinToString("\n"),
                                style = COUITheme.textStyles.bodyXS.copy(fontFamily = FontFamily.Monospace),
                                color = colors.labelSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp)
                                    .verticalScroll(logScroll)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorOsFindMySignOutScreen(
    onBack: () -> Unit,
    onSignedOut: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme

    var summary by remember { mutableStateOf<FindMyAccountSummary?>(null) }
    var signingOut by remember { mutableStateOf(false) }

    LaunchedEffect(context) {
        summary = withContext(Dispatchers.IO) { FindMyAccountManager.readSummary(context) }
    }

    BackHandler(enabled = !signingOut) { onBack() }

    CouiPage(
        title = "Sign Out of iCloud",
        onBack = { if (!signingOut) onBack() },
        topBarStyle = CouiTopBarStyle.Large
    ) {
        item(key = "stored_data") {
            val s = summary
            CouiCardSection(title = "Stored Find My Data") {
                item {
                    BasicComponent(
                        title = "BeaconStore Keys",
                        summary = when {
                            s == null -> "Checking…"
                            s.recordCount == 0 -> "No keys stored"
                            else -> "${s.recordCount} key record(s) stored (${s.recordNames.joinToString(", ")})"
                        }
                    )
                }
                item {
                    BasicComponent(
                        title = "iCloud Session",
                        summary = when {
                            s == null -> "Checking…"
                            s.hasAccountToken -> "Signed in (encrypted token stored)"
                            else -> "No active iCloud token"
                        }
                    )
                }
            }
        }

        item(key = "signout_details") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "What happens when you sign out?",
                        style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.labelPrimary
                    )
                    Text(
                        text = "• Your iCloud Find My session and encrypted account token will be removed.\n" +
                            "• All stored Find My BeaconStore keys, cached locations, and derived BLE/LTK caches will be forgotten.\n" +
                            "• Background Find My auto-refresh will be turned off.",
                        style = COUITheme.textStyles.bodyS,
                        color = colors.labelSecondary
                    )
                    Text(
                        text = "You can sign back in anytime with your Apple Account and device passcode to recover your Find My keys from iCloud.",
                        style = COUITheme.textStyles.bodyXS,
                        color = colors.labelSecondary
                    )
                }
            }
        }

        item(key = "signout_actions") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = {
                        if (signingOut) return@Button
                        signingOut = true
                        scope.launch {
                            FindMyAccountManager.signOutAndForgetKeys(context)
                            signingOut = false
                            onSignedOut()
                        }
                    },
                    enabled = !signingOut,
                    colors = ButtonDefaults.buttonColors(
                        color = colors.error,
                        contentColor = colors.onError
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (signingOut) "Signing Out…" else "Sign Out & Forget Keys",
                        color = colors.onError
                    )
                }

                Button(
                    onClick = { if (!signingOut) onBack() },
                    enabled = !signingOut,
                    colors = ButtonDefaults.buttonColors(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Cancel",
                        color = colors.labelPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorOsFindMyMapScreen(
    onClose: () -> Unit,
    onNeedsLogin: () -> Unit
) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }
    val account = remember(context) { FindMyKeyVault.forAccount(context) }
    val locations = remember(context) { FindMyKeyVault.forLocation(context) }
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme

    var items by remember { mutableStateOf<List<FindMyItem>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var showNearby by remember { mutableStateOf(false) }
    var showLeftBehind by remember { mutableStateOf(false) }
    var showSignOut by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var autoEnabled by remember { mutableStateOf(FindMyAutoRefresh.isEnabled(context)) }
    var autoInfo by remember { mutableStateOf(FindMyAutoRefresh.lastRun(context)) }
    var needsSignIn by remember { mutableStateOf(false) }
    val places = remember { mutableStateMapOf<Pair<Double, Double>, String?>() }
    val batteries = rememberFindMyBatteries()

    val leftBehindMonitor = remember(context) {
        (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
    }
    val leftBehindState = leftBehindMonitor?.state?.collectAsState()?.value

    suspend fun reload() {
        val snapshot = withContext(Dispatchers.IO) { readItems(keys, locations) }
        items = snapshot.first
        autoInfo = FindMyAutoRefresh.lastRun(context)
        autoEnabled = FindMyAutoRefresh.isEnabled(context)
        needsSignIn = FindMyAutoRefresh.lastResult(context) == FindMyRefreshResult.SIGN_IN_REQUIRED
    }

    LaunchedEffect(keys, locations) { reload() }

    // Pre-start NearbyFinder BLE scanning + Owner GATT warm-up as soon as the Find My page opens
    // so tapping Find Nearby shows live RSSI immediately (0ms wait) and Case Play Sound is instant.
    val lifecycleOwner = LocalLifecycleOwner.current
    val sharedFinder = remember(context) { NearbyFinder.getInstance(context) }
    val sharedFinderState by sharedFinder.state.collectAsState()
    val sharedCasePlayer = remember(context) {
        CaseSoundPlayer.getInstance(context).apply { setMode(CaseSoundMode.AUTO) }
    }
    DisposableEffect(sharedFinder, sharedCasePlayer, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    sharedFinder.acquire("coloros_findmy_map")
                    sharedCasePlayer.refreshOwnerBridgeStatus()
                    sharedCasePlayer.warmUp()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    sharedFinder.release("coloros_findmy_map")
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            sharedFinder.release("coloros_findmy_map")
        }
    }
    val mapLiveCaseMac = sharedFinderState.targets[NearbyTargetKind.CASE]?.matchedMac
    LaunchedEffect(mapLiveCaseMac) {
        if (!mapLiveCaseMac.isNullOrBlank()) {
            sharedCasePlayer.warmUp(preferredMac = mapLiveCaseMac)
        }
    }

    remember(context) {
        Configuration.getInstance().apply {
            load(context, context.getSharedPreferences("osmdroid", android.content.Context.MODE_PRIVATE))
            userAgentValue = "LibrePodsApp/" + context.packageName
        }
        true
    }

    // Always pick the newer report per part: iCloud Find My vs local Bluetooth/BLE sighting
    val mergedItems = remember(items, leftBehindState) {
        val sightings = leftBehindState?.targetSightings.orEmpty()
        items.map { item ->
            val kind = when (item.record.lowercase(Locale.ROOT)) {
                "left" -> NearbyTargetKind.LEFT_BUD
                "right" -> NearbyTargetKind.RIGHT_BUD
                else -> NearbyTargetKind.CASE
            }
            val localSighting = sightings[kind]
            val localPoint = when {
                localSighting != null -> FindMyPoint(
                    publishedAtEpochMs = localSighting.timestampMs,
                    latitude = localSighting.location.latitude,
                    longitude = localSighting.location.longitude,
                    accuracy = localSighting.location.accuracyMeters.toInt().coerceAtLeast(1),
                    confidence = 100,
                    sourceLabel = "Local"
                )
                else -> null
            }
            val icloudPoint = item.latest
            val winner = when {
                localPoint != null && (icloudPoint == null || localPoint.publishedAtEpochMs > icloudPoint.publishedAtEpochMs) ->
                    localPoint
                else -> icloudPoint
            }
            item.copy(latest = winner)
        }
    }

    val points = remember(mergedItems) {
        mergedItems.mapNotNull { item -> item.latest?.let { item to it } }
    }
    LaunchedEffect(points) {
        points.map { it.second.latitude to it.second.longitude }
            .distinct()
            .filter { it !in places && isValidMapCoordinate(it.first, it.second) }
            .forEach { (latitude, longitude) ->
                places[latitude to longitude] = lookUpAddress(context, latitude, longitude)
            }
    }
    fun loc(en: String, @Suppress("UNUSED_PARAMETER") de: String) = en
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val debugMode = LocalDebugMode.current

    val caseBmp = remember(context) {
        runCatching { BitmapFactory.decodeResource(context.resources, coreR.drawable.img_airpods_pro_3_case) }.getOrNull()
    }
    val budsBmp = remember(context) {
        runCatching { BitmapFactory.decodeResource(context.resources, coreR.drawable.img_airpods_pro_3_buds) }.getOrNull()
    }
    val leftBmp = remember(budsBmp) {
        budsBmp?.let { runCatching { Bitmap.createBitmap(it, 0, 0, it.width / 2, it.height) }.getOrNull() }
    }
    val rightBmp = remember(budsBmp) {
        budsBmp?.let { runCatching { Bitmap.createBitmap(it, it.width / 2, 0, it.width - it.width / 2, it.height) }.getOrNull() }
    }

    fun findComponent(vararg needles: String): FindMyItem? =
        mergedItems.firstOrNull { item ->
            val low = item.label.lowercase(Locale.ROOT)
            needles.any { low.contains(it) }
        }

    val caseItem = findComponent("case", "ladecase", "etui") ?: mergedItems.getOrNull(0)
    val leftItem = findComponent("left", "links", "linker") ?: mergedItems.getOrNull(1)
    val rightItem = findComponent("right", "rechts", "rechter") ?: mergedItems.getOrNull(2)

    fun triggerSyncNow() {
        if (busy) return
        scope.launch {
            busy = true
            status = loc("Synchronizing location…", "Standort wird synchronisiert…")
            status = FindMyAutoRefresh.describe(context, FindMyAutoRefresh.refresh(context))
            reload()
            busy = false
        }
    }

    BackHandler(enabled = showNearby || showLeftBehind || showSignOut || expanded) {
        when {
            showNearby -> showNearby = false
            showLeftBehind -> showLeftBehind = false
            showSignOut -> showSignOut = false
            else -> expanded = false
        }
    }

    if (showNearby) {
        val initialTarget = when (selected?.lowercase(Locale.ROOT)) {
            "left" -> NearbyTargetKind.LEFT_BUD
            "right" -> NearbyTargetKind.RIGHT_BUD
            else -> NearbyTargetKind.CASE
        }
        ColorOsFindMyNearbyScreen(
            initialTarget = initialTarget,
            caseBmp = caseBmp,
            leftBmp = leftBmp,
            rightBmp = rightBmp,
            onClose = { showNearby = false }
        )
        return
    }

    if (showLeftBehind) {
        ColorOsFindMyLeftBehindScreen(
            onClose = { showLeftBehind = false }
        )
        return
    }

    if (showSignOut) {
        ColorOsFindMySignOutScreen(
            onBack = { showSignOut = false },
            onSignedOut = {
                showSignOut = false
                onNeedsLogin()
            }
        )
        return
    }

    if (expanded) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.backgroundWithCard)
        ) {
            ColorOsOsmMap(
                points = points,
                selected = selected,
                onPinClick = { record -> selected = if (selected == record) null else record },
                onMapClick = { expanded = false },
                modifier = Modifier.fillMaxSize()
            )
            OsmAttribution(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(8.dp)
            )
            Box(modifier = Modifier.padding(top = statusTop + 10.dp, start = 16.dp)) {
                IconButton(onClick = { expanded = false }) {
                    Icon(
                        imageVector = COUIIcons.Back,
                        contentDescription = "Back",
                        tint = colors.labelPrimary,
                    )
                }
            }
        }
        return
    }

    CouiPage(
        title = "Find My",
        onBack = onClose,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        if (needsSignIn || !account.exists()) {
            item(key = "sign_in_needed_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "iCloud session expired",
                            style = COUITheme.textStyles.headlineXS,
                            color = colors.error
                        )
                        Text(
                            text = "Sign in with iCloud again to continue refreshing Find My locations.",
                            style = COUITheme.textStyles.bodyS,
                            color = colors.labelSecondary
                        )
                        Button(
                            onClick = onNeedsLogin,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                color = colors.primary,
                                contentColor = Color.White
                            )
                        ) {
                            Text(text = "Sign in again")
                        }
                    }
                }
            }
        }

        // Map Card
        item(key = "map_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                ) {
                    ColorOsOsmMap(
                        points = points,
                        selected = selected,
                        onPinClick = { record -> selected = if (selected == record) null else record },
                        onMapClick = { expanded = true },
                        modifier = Modifier.fillMaxSize()
                    )
                    OsmAttribution(modifier = Modifier.align(Alignment.TopEnd).padding(8.dp))
                    if (points.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(12.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.Black.copy(alpha = 0.68f))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = loc(
                                    "No sighting yet. Tap Synchronize below.",
                                    "Noch keine Sichtung. Unten auf Synchronisieren tippen."
                                ),
                                color = Color.White,
                                style = COUITheme.textStyles.bodyXS,
                            )
                        }
                    }
                }
            }
        }

        // Devices Card (Case / Left AirPod / Right AirPod)
        item(key = "devices_card") {
            val componentRows = listOf(
                Triple(loc("Charging Case", "Ladecase"), caseBmp, caseItem to NearbyTargetKind.CASE),
                Triple(loc("Left AirPod", "Linker AirPod"), leftBmp, leftItem to NearbyTargetKind.LEFT_BUD),
                Triple(loc("Right AirPod", "Rechter AirPod"), rightBmp, rightItem to NearbyTargetKind.RIGHT_BUD)
            )
            CouiCardSection(title = loc("Devices", "Geräte")) {
                componentRows.forEach { (title, bmp, pair) ->
                    val (item, kind) = pair
                    item {
                        val isSelected = item != null && selected == item.record
                        val latest = item?.latest
                        val battery = batteries[kind]
                        val place = latest?.let { places[it.latitude to it.longitude] }
                        val summaryText = if (latest != null) {
                            val ageMin = ((System.currentTimeMillis() - latest.publishedAtEpochMs) / 60_000L).coerceAtLeast(0L)
                            val ageText = when {
                                ageMin < 1L -> loc("Just now", "Gerade eben")
                                ageMin < 60L -> loc("${ageMin}m ago", "vor ${ageMin} Min.")
                                else -> loc("${ageMin / 60}h ago", "vor ${ageMin / 60} Std.")
                            }
                            val where = place ?: String.format(Locale.US, "%.4f, %.4f", latest.latitude, latest.longitude)
                            "$ageText · ${latest.sourceLabel} • $where"
                        } else {
                            loc("No location available yet", "Noch kein Standort verfügbar")
                        }
                        BasicComponent(
                            title = title,
                            summary = summaryText,
                            selected = isSelected,
                            enabled = item != null,
                            onClick = if (item != null) {
                                { selected = if (selected == item.record) null else item.record }
                            } else null,
                            startAction = {
                                Box(
                                    modifier = Modifier
                                        .size(46.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(colors.container4),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = title,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.size(36.dp)
                                        )
                                    }
                                }
                            },
                            endActions = if (battery != null || latest != null) {
                                {
                                    Column(
                                        horizontalAlignment = Alignment.End,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        battery?.let { ColorOsBatteryBadge(it) }
                                        if (latest != null) {
                                            Button(
                                                onClick = { colorOsNavigate(context, latest.latitude, latest.longitude) },
                                                minWidth = ButtonDefaults.MinWidthSmall,
                                                minHeight = ButtonDefaults.MinHeightSmall,
                                                insideMargin = ButtonDefaults.InsideMarginSmall,
                                                colors = ButtonDefaults.buttonColors(
                                                    color = colors.secondary,
                                                    contentColor = colors.primaryText
                                                )
                                            ) {
                                                Text(
                                                    text = loc("Route", "Route"),
                                                    style = ButtonDefaults.textStyleSmall(),
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            }
                                        }
                                    }
                                }
                            } else null
                        )
                    }
                }
            }
        }

        // Nearby Finding & Notify When Left Behind entries (English)
        item(key = "nearby_entry") {
            val lbZoneCount = leftBehindState?.safeZones?.size ?: 0
            val lbSummary = if (leftBehindState?.enabled == true) {
                if (lbZoneCount > 0) "On • $lbZoneCount Safe ${if (lbZoneCount == 1) "Zone" else "Zones"}" else "On"
            } else {
                "Off"
            }
            CouiCardSection(title = "Nearby & Alerts") {
                item {
                    ArrowPreference(
                        title = "Find Nearby",
                        summary = "Locate Charging Case, Left & Right AirPod via Bluetooth signal",
                        onClick = { showNearby = true }
                    )
                }
                item {
                    ArrowPreference(
                        title = "Notify When Left Behind",
                        summary = lbSummary,
                        onClick = { showLeftBehind = true }
                    )
                }
            }
        }

        // Synchronization section
        item(key = "sync_section") {
            CouiCardSection(title = loc("Synchronization", "Synchronisierung")) {
                item {
                    BasicComponent(
                        title = if (busy) loc("Synchronizing…", "Synchronisiere…")
                        else loc("Synchronize location now", "Standort jetzt synchronisieren"),
                        titleColor = BasicComponentDefaults.titleColor(
                            color = if (busy) colors.labelSecondary else colors.labelPrimary
                        ),
                        summary = status,
                        enabled = !busy,
                        onClick = { triggerSyncNow() }
                    )
                }
                item {
                    SwitchPreference(
                        title = loc("Synchronize automatically", "Automatisch synchronisieren"),
                        summary = autoInfo?.let {
                            loc("Updates every 15 min • $it", "Aktualisiert alle 15 Min. • $it")
                        } ?: loc("Updates every 15 minutes in background.", "Aktualisiert alle 15 Minuten im Hintergrund."),
                        checked = autoEnabled,
                        enabled = true,
                        onCheckedChange = { enabled ->
                            autoEnabled = enabled
                            FindMyAutoRefresh.setEnabled(context, enabled)
                            autoInfo = FindMyAutoRefresh.lastRun(context)
                        }
                    )
                }
            }
        }

        // iCloud Account section
        item(key = "icloud_account_section") {
            CouiCardSection(title = "iCloud Account") {
                if (!account.exists()) {
                    item {
                        ArrowPreference(
                            title = "Sign in with iCloud",
                            summary = "iCloud session expired. Tap to sign in again.",
                            onClick = onNeedsLogin
                        )
                    }
                }
                item {
                    ArrowPreference(
                        title = "Sign Out of iCloud",
                        summary = "Forget stored Find My keys and sign out",
                        onClick = { showSignOut = true }
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorOsOsmMap(
    points: List<Pair<FindMyItem, FindMyPoint>>,
    selected: String?,
    onMapClick: () -> Unit,
    modifier: Modifier = Modifier,
    onPinClick: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val colors = COUITheme.colorScheme
    val currentOnPinClick by rememberUpdatedState(onPinClick)
    val mapView = remember {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(org.osmdroid.views.CustomZoomButtonsController.Visibility.NEVER)
            minZoomLevel = 4.0
            maxZoomLevel = 19.0
            controller.setZoom(15.0)
            controller.setCenter(
                points.firstOrNull { isValidMapCoordinate(it.second.latitude, it.second.longitude) }
                    ?.second?.let { GeoPoint(it.latitude, it.longitude) }
                    ?: GeoPoint(51.163375, 10.447683)
            )
        }
    }

    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose { mapView.onPause() }
    }

    // Tint raster tiles to match ColorOS light/dark surface palette.
    LaunchedEffect(mapView, colors.surface, colors.labelPrimary) {
        mapView.overlayManager.tilesOverlay.setColorFilter(
            mapTileColorFilter(surface = colors.surface, onSurface = colors.labelPrimary)
        )
        mapView.invalidate()
    }

    LaunchedEffect(points, selected, colors) {
        mapView.overlays.clear()
        mapView.overlays.add(
            org.osmdroid.views.overlay.MapEventsOverlay(object : org.osmdroid.events.MapEventsReceiver {
                override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                    onMapClick()
                    return true
                }
                override fun longPressHelper(p: GeoPoint?): Boolean = false
            })
        )
        // Draw the selected component last so it stays on top when pins overlap.
        points.sortedBy { it.first.record == selected }.forEach { (item, point) ->
            if (!isValidMapCoordinate(point.latitude, point.longitude)) return@forEach
            val isSelected = item.record == selected
            val marker = Marker(mapView).apply {
                position = GeoPoint(point.latitude, point.longitude)
                title = item.label
                snippet = "${ago(point.publishedAtEpochMs)} · ${point.sourceLabel}"
                icon = buildMapPin(
                    context = context,
                    glyph = when (item.record.lowercase(Locale.ROOT)) {
                        "left" -> R.drawable.airpods_pro_left_notification
                        "right" -> R.drawable.airpods_pro_right_notification
                        else -> R.drawable.airpods_pro_case_notification
                    },
                    container = Color.White,
                    content = Color.Black,
                    outline = colors.surface,
                    scale = if (isSelected) 1.25f else 1f
                )
                setAnchor(Marker.ANCHOR_CENTER, MAP_PIN_ANCHOR_Y)
                setOnMarkerClickListener { _, _ ->
                    currentOnPinClick(item.record)
                    true
                }
            }
            mapView.overlays.add(marker)
        }
        mapView.invalidate()
        if (selected != null) {
            val selectedPoint = points.firstOrNull { it.first.record == selected }?.second
            if (selectedPoint != null) {
                moveOsmMapSafely(mapView, selectedPoint.latitude, selectedPoint.longitude)
            }
        } else if (points.isNotEmpty()) {
            fitOsmMapPoints(mapView, points.map { it.second })
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

private const val COLOR_OS_BATTERY_STALE_MS = 60 * 60_000L

@Composable
private fun ColorOsBatteryBadge(battery: Battery, modifier: Modifier = Modifier) {
    val colors = COUITheme.colorScheme
    val stale = System.currentTimeMillis() - battery.timestamp >= COLOR_OS_BATTERY_STALE_MS
    val lastKnown = stale || battery.status == BatteryStatus.DISCONNECTED
    val charging = !lastKnown && (
        battery.status == BatteryStatus.CHARGING || battery.status == BatteryStatus.OPTIMIZED_CHARGING
    )
    val accent = if (battery.level > 25) colors.primary else colors.error

    Row(
        modifier = modifier.alpha(if (lastKnown) 0.6f else 1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                progress = { battery.level / 100f },
                modifier = Modifier.size(20.dp),
                color = accent,
                trackColor = colors.container4,
                strokeWidth = 3.dp,
                gapSize = 0.dp
            )
            if (charging) {
                Icon(
                    imageVector = LocalIcons.current.Bolt,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(10.dp)
                )
            }
        }
        Column {
            Text(
                text = "${battery.level}%",
                style = COUITheme.textStyles.bodyS,
                fontWeight = FontWeight.Medium,
                color = colors.labelPrimary
            )
            if (stale) {
                Text(
                    text = formatRelativeAge(battery.timestamp),
                    style = COUITheme.textStyles.bodyXS,
                    color = colors.labelSecondary
                )
            }
        }
    }
}

private fun colorOsNavigate(context: android.content.Context, latitude: Double, longitude: Double) {
    val navigation = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("google.navigation:q=$latitude,$longitude&mode=d")
    ).setPackage("com.google.android.apps.maps")
    if (runCatching { context.startActivity(navigation) }.isSuccess) return
    val fallback = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("geo:$latitude,$longitude?q=$latitude,$longitude(FindMy)")
    )
    runCatching { context.startActivity(fallback) }
}

/**
 * Authentic COUI 17 BLE Nearby Finding screen for the ColorOS fallback UI (English).
 * Displays live dBm (no percentages), AirPods Pro 3 artwork per component, out-of-case badges,
 * and collapsible debug telemetry.
 */
@Composable
private fun ColorOsFindMyNearbyScreen(
    initialTarget: NearbyTargetKind,
    caseBmp: Bitmap?,
    leftBmp: Bitmap?,
    rightBmp: Bitmap?,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val finder = remember(context) { NearbyFinder.getInstance(context) }
    val budSoundPlayer = remember(context) { BudSoundPlayer(context) }
    val caseSoundPlayer = remember(context) {
        CaseSoundPlayer.getInstance(context).apply { setMode(CaseSoundMode.AUTO) }
    }
    val state by finder.state.collectAsState()
    val budSoundState by budSoundPlayer.state.collectAsState()
    val caseSoundState by caseSoundPlayer.state.collectAsState()
    val batteries = rememberFindMyBatteries()
    val colors = COUITheme.colorScheme

    var selectedTarget by remember { mutableStateOf(initialTarget) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        finder.stop()
        finder.acquire("coloros_findmy_nearby")
    }

    DisposableEffect(finder, budSoundPlayer, caseSoundPlayer, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    finder.acquire("coloros_findmy_nearby")
                    budSoundPlayer.startMonitoring()
                    caseSoundPlayer.refreshOwnerBridgeStatus()
                    caseSoundPlayer.warmUp()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    finder.release("coloros_findmy_nearby")
                    budSoundPlayer.stopMonitoring()
                    budSoundPlayer.stop()
                    if (caseSoundPlayer.state.value.isPlaying) {
                        caseSoundPlayer.stopSound()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            finder.release("coloros_findmy_nearby")
            budSoundPlayer.release()
            if (caseSoundPlayer.state.value.isPlaying) {
                caseSoundPlayer.stopSound()
            }
        }
    }

    val focused = state.targets[selectedTarget] ?: NearbyTargetReading(kind = selectedTarget)
    val liveCaseMac = state.targets[NearbyTargetKind.CASE]?.matchedMac
    LaunchedEffect(liveCaseMac) {
        if (!liveCaseMac.isNullOrBlank()) {
            caseSoundPlayer.warmUp(preferredMac = liveCaseMac)
        }
    }

    fun accentFor(level: NearbyProximityLevel, stale: Boolean): Color {
        if (stale || level == NearbyProximityLevel.NO_SIGNAL || level == NearbyProximityLevel.SIGNAL_LOST) {
            return colors.labelSecondary
        }
        return when (level) {
            NearbyProximityLevel.IMMEDIATE -> colors.green
            NearbyProximityLevel.VERY_NEAR -> colors.primary
            NearbyProximityLevel.NEAR -> colors.blue
            NearbyProximityLevel.FAR -> colors.orange
            NearbyProximityLevel.NO_SIGNAL,
            NearbyProximityLevel.SIGNAL_LOST -> colors.labelSecondary
        }
    }

    val activeColor by animateColorAsState(
        targetValue = accentFor(focused.proximity, focused.isStale),
        animationSpec = tween(220),
        label = "cosNearbyColor"
    )
    val animatedLevel by animateFloatAsState(
        targetValue = focused.signalLevel.coerceIn(0f, 1f),
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "cosNearbyLevel"
    )
    val pulseTransition = rememberInfiniteTransition(label = "cosPulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (focused.proximity) {
                    NearbyProximityLevel.IMMEDIATE -> 850
                    NearbyProximityLevel.VERY_NEAR -> 1200
                    NearbyProximityLevel.NEAR -> 1650
                    else -> 2200
                },
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "cosPulseVal"
    )
    val ringBg = colors.divider
    val hasSignal = focused.signalLevel > 0f && focused.smoothedRssi != null

    CouiPage(
        title = "Find Nearby",
        subtitle = when {
            !state.isScanning -> "Scan paused"
            state.hasBeaconKeys -> "BLE scan active · ${state.derivedMacCount} target MACs"
            else -> "Local Bluetooth fallback (no iCloud)"
        },
        onBack = {
            budSoundPlayer.stop()
            caseSoundPlayer.stopSound()
            onClose()
        },
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        if (!state.hasBeaconKeys && state.bluetoothEnabled && state.hasScanPermission) {
            item(key = "no_icloud_info") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 14.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Local Bluetooth Mode (No iCloud)",
                            style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.labelPrimary
                        )
                        Text(
                            text = if (state.hasLocalMagicKeys) {
                                "Using local Continuity (IRK / ENC_KEY) & connected RSSI fallback. Earbuds, open Charging Case, and Bud sounds work without iCloud; closed-Case Find My beacons require iCloud sign-in."
                            } else {
                                "Using local Bluetooth model-ID & connected RSSI fallback. Earbuds, open Charging Case, and Bud sounds work without iCloud; closed-Case Find My beacons require iCloud sign-in."
                            },
                            style = COUITheme.textStyles.bodyS,
                            color = colors.labelSecondary
                        )
                    }
                }
            }
        }

        if (!state.bluetoothEnabled) {
            item(key = "bt_off") {
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = "Bluetooth is off",
                            titleColor = BasicComponentDefaults.titleColor(color = colors.error),
                            summary = "Turn on Bluetooth to locate your AirPods nearby."
                        )
                    }
                }
            }
        } else if (!state.hasScanPermission) {
            item(key = "bt_perm") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Bluetooth scan permission is required for Nearby Finding.",
                            style = COUITheme.textStyles.bodyL,
                            color = colors.labelPrimary
                        )
                        Button(
                            onClick = {
                                val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_SCAN,
                                        Manifest.permission.BLUETOOTH_CONNECT
                                    )
                                } else {
                                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                                }
                                permissionLauncher.launch(perms)
                            },
                            colors = ButtonDefaults.buttonColorsPrimary()
                        ) {
                            Text("Grant permission")
                        }
                    }
                }
            }
        }

        // COUI 17 Compass-Glow Radar Card (direct dBm, no %)
        item(key = "radar_card") {
            val isDark = isSystemInDarkTheme()
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (focused.isStale) 0.78f else 1f)
                        .padding(horizontal = 20.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = focused.kind.label,
                            style = COUITheme.textStyles.headlineXS,
                            color = colors.labelPrimary
                        )
                        if (focused.isOutOfCase) {
                            TagView(
                                text = "Out of case",
                                colors = TagViewDefaults.tagViewColors(
                                    containerColor = colors.secondary,
                                    contentColor = colors.primaryText
                                )
                            )
                        }
                    }

                    Box(
                        modifier = Modifier.size(228.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val maxR = size.minDimension / 2f * 0.78f
                            val haloR = maxR * 1.24f
                            val accentLive = !focused.isStale && hasSignal

                            // 1. ColorOS 17 Compass outer luminous glass halo
                            drawCircle(
                                brush = Brush.radialGradient(
                                    0.55f to if (isDark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.03f),
                                    0.78f to if (isDark) Color(0xFFEBF0FF).copy(alpha = 0.16f) else activeColor.copy(alpha = 0.11f),
                                    0.86f to if (isDark && accentLive) activeColor.copy(alpha = 0.16f) else if (isDark) Color.White.copy(alpha = 0.13f) else Color.Black.copy(alpha = 0.06f),
                                    1.0f to Color.Transparent,
                                    center = center,
                                    radius = haloR
                                ),
                                radius = haloR,
                                center = center
                            )

                            // 2. Deep frosted Compass dial body
                            drawCircle(
                                brush = Brush.radialGradient(
                                    0.0f to if (isDark) Color(0xFF242529) else Color(0xFFFFFFFF),
                                    0.62f to if (isDark) Color(0xFF18191C) else Color(0xFFF5F6F8),
                                    0.90f to if (isDark) Color(0xFF121316) else Color(0xFFECEEF2),
                                    1.0f to if (isDark) Color(0xFF25272C) else Color(0xFFE0E3EA),
                                    center = center,
                                    radius = maxR
                                ),
                                radius = maxR,
                                center = center
                            )

                            // 3. Soft center accent radial glow behind dBm readout
                            val centerGlowAlpha = if (accentLive) 0.18f + 0.20f * animatedLevel else 0.11f
                            drawCircle(
                                brush = Brush.radialGradient(
                                    0.0f to activeColor.copy(alpha = centerGlowAlpha),
                                    0.55f to activeColor.copy(alpha = centerGlowAlpha * 0.35f),
                                    1.0f to Color.Transparent,
                                    center = center,
                                    radius = maxR * 0.72f
                                ),
                                radius = maxR * 0.72f,
                                center = center
                            )

                            // 4. Compass precision tick ring (72 ticks, every 6th major)
                            val activeSweepDeg = 360f * animatedLevel
                            val tickOuter = maxR * 0.87f
                            for (i in 0 until 72) {
                                val deg = i * 5f
                                val rad = Math.toRadians((deg - 90.0))
                                val isMajor = i % 6 == 0
                                val tickInner = if (isMajor) maxR * 0.76f else maxR * 0.805f
                                val inActive = hasSignal && deg <= activeSweepDeg
                                val tickColor = when {
                                    inActive && !focused.isStale -> activeColor.copy(alpha = if (isMajor) 0.92f else 0.62f)
                                    isDark -> Color.White.copy(alpha = if (isMajor) 0.46f else 0.20f)
                                    else -> Color.Black.copy(alpha = if (isMajor) 0.38f else 0.16f)
                                }
                                val cosA = kotlin.math.cos(rad).toFloat()
                                val sinA = kotlin.math.sin(rad).toFloat()
                                drawLine(
                                    color = tickColor,
                                    start = Offset(center.x + tickInner * cosA, center.y + tickInner * sinA),
                                    end = Offset(center.x + tickOuter * cosA, center.y + tickOuter * sinA),
                                    strokeWidth = if (isMajor) 1.5.dp.toPx() else 1.0.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                            }

                            // 5. Outer specular frosted glass bezel (bright top/bottom highlights like ColorOS Compass)
                            drawCircle(
                                brush = Brush.verticalGradient(
                                    0.0f to if (isDark) Color.White.copy(alpha = 0.68f) else Color.White.copy(alpha = 0.85f),
                                    0.34f to if (isDark) Color.White.copy(alpha = 0.19f) else Color.Black.copy(alpha = 0.20f),
                                    0.66f to if (isDark) Color.White.copy(alpha = 0.15f) else Color.Black.copy(alpha = 0.15f),
                                    1.0f to if (isDark) Color.White.copy(alpha = 0.54f) else Color.White.copy(alpha = 0.72f),
                                    startY = center.y - maxR,
                                    endY = center.y + maxR
                                ),
                                radius = maxR,
                                center = center,
                                style = Stroke(width = 2.0.dp.toPx())
                            )

                            // Inner frosted bezel + center readout ring
                            val innerRim = if (isDark) Color.White.copy(alpha = 0.15f) else Color.Black.copy(alpha = 0.10f)
                            drawCircle(innerRim, maxR - 4.5.dp.toPx(), center, style = Stroke(width = 1.1.dp.toPx()))
                            drawCircle(innerRim, maxR * 0.44f, center, style = Stroke(width = 1.1.dp.toPx()))

                            // 6. Luminous sonar pulse wave while scanning
                            if (state.isScanning) {
                                val waveR = maxR * (0.42f + 0.56f * pulse)
                                val waveAlpha = (1f - pulse) * if (animatedLevel > 0f) 0.50f else 0.24f
                                drawCircle(
                                    color = activeColor.copy(alpha = waveAlpha * 0.34f),
                                    radius = waveR,
                                    center = center,
                                    style = Stroke(width = 6.5.dp.toPx())
                                )
                                drawCircle(
                                    color = activeColor.copy(alpha = waveAlpha),
                                    radius = waveR,
                                    center = center,
                                    style = Stroke(width = 1.8.dp.toPx())
                                )
                            }

                            // 7. Multi-pass glowing signal sweep arc + glowing leading orb
                            if (animatedLevel > 0.01f) {
                                val arcR = maxR - 2.2.dp.toPx()
                                val arcTopLeft = Offset(center.x - arcR, center.y - arcR)
                                val arcSize = Size(arcR * 2f, arcR * 2f)
                                val sweep = 360f * animatedLevel

                                drawArc(
                                    color = activeColor.copy(alpha = 0.18f),
                                    startAngle = -90f,
                                    sweepAngle = sweep,
                                    useCenter = false,
                                    topLeft = arcTopLeft,
                                    size = arcSize,
                                    style = Stroke(width = 14.dp.toPx(), cap = StrokeCap.Round)
                                )
                                drawArc(
                                    color = activeColor.copy(alpha = 0.38f),
                                    startAngle = -90f,
                                    sweepAngle = sweep,
                                    useCenter = false,
                                    topLeft = arcTopLeft,
                                    size = arcSize,
                                    style = Stroke(width = 8.5.dp.toPx(), cap = StrokeCap.Round)
                                )
                                drawArc(
                                    color = activeColor,
                                    startAngle = -90f,
                                    sweepAngle = sweep,
                                    useCenter = false,
                                    topLeft = arcTopLeft,
                                    size = arcSize,
                                    style = Stroke(width = 4.0.dp.toPx(), cap = StrokeCap.Round)
                                )
                                drawArc(
                                    color = Color.White.copy(alpha = 0.48f),
                                    startAngle = -90f,
                                    sweepAngle = sweep,
                                    useCenter = false,
                                    topLeft = arcTopLeft,
                                    size = arcSize,
                                    style = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round)
                                )

                                // Glowing leading tip orb
                                val tipRad = Math.toRadians((-90.0 + sweep))
                                val tipCenter = Offset(
                                    center.x + arcR * kotlin.math.cos(tipRad).toFloat(),
                                    center.y + arcR * kotlin.math.sin(tipRad).toFloat()
                                )
                                val orbR = 10.dp.toPx()
                                drawCircle(
                                    brush = Brush.radialGradient(
                                        0.0f to Color.White,
                                        0.35f to activeColor,
                                        0.65f to activeColor.copy(alpha = 0.30f),
                                        1.0f to Color.Transparent,
                                        center = tipCenter,
                                        radius = orbR
                                    ),
                                    radius = orbR,
                                    center = tipCenter
                                )
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = if (hasSignal) String.format(Locale.US, "%.0f", focused.smoothedRssi) else "–",
                                fontSize = 36.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (hasSignal && !focused.isStale && isDark) Color.White else activeColor
                            )
                            Text(
                                text = if (hasSignal) "dBm" else "no signal",
                                style = COUITheme.textStyles.bodyXS,
                                color = colors.labelSecondary
                            )
                        }
                    }

                    Text(
                        text = focused.proximity.label,
                        style = COUITheme.textStyles.headlineXS,
                        color = activeColor,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Device Components Card
        item(key = "components_card") {
            val rows = listOf(
                Triple(NearbyTargetKind.CASE, caseBmp, state.targets[NearbyTargetKind.CASE]),
                Triple(NearbyTargetKind.LEFT_BUD, leftBmp, state.targets[NearbyTargetKind.LEFT_BUD]),
                Triple(NearbyTargetKind.RIGHT_BUD, rightBmp, state.targets[NearbyTargetKind.RIGHT_BUD])
            )
            CouiCardSection(title = "Device Components") {
                rows.forEachIndexed { idx, (kind, bmp, readingOpt) ->
                    item {
                        val r = readingOpt ?: NearbyTargetReading(kind = kind)
                        val isSel = selectedTarget == kind
                        val acc = accentFor(r.proximity, r.isStale)
                        val rowProg by animateFloatAsState(r.signalLevel.coerceIn(0f, 1f), tween(180), label = "cosRow$idx")
                        val rHasSig = r.signalLevel > 0f && r.smoothedRssi != null

                        val isCaseRow = kind == NearbyTargetKind.CASE
                        val budTarget = when (kind) {
                            NearbyTargetKind.LEFT_BUD -> BudSoundTarget.LEFT
                            NearbyTargetKind.RIGHT_BUD -> BudSoundTarget.RIGHT
                            NearbyTargetKind.CASE -> null
                        }
                        val rowPlaying = if (isCaseRow) {
                            caseSoundState.isPlaying
                        } else {
                            budSoundState.isPlaying && (
                                budSoundState.activeTarget == budTarget ||
                                    budSoundState.activeTarget == BudSoundTarget.BOTH
                            )
                        }
                        val rowBusy = isCaseRow && caseSoundState.isBusy && !caseSoundState.isPlaying
                        val rowDimmed = !isCaseRow && budTarget != null && (
                            budSoundState.isTargetBlockedByInEar(budTarget) ||
                                !budSoundState.bluetoothAudioConnected
                        )

                        BasicComponent(
                            title = kind.label,
                            summary = buildString {
                                append(r.proximity.label)
                                if (rHasSig) {
                                    append(String.format(Locale.US, " · %.0f dBm", r.smoothedRssi))
                                }
                                if (r.isOutOfCase) append(" · Out of case")
                                r.msSinceLastPacket?.let {
                                    append(String.format(Locale.US, " · %.1fs ago", it / 1000f))
                                }
                            },
                            selected = isSel,
                            onClick = { selectedTarget = kind },
                            startAction = {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .background(colors.container4),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = kind.label,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.size(34.dp)
                                        )
                                    }
                                }
                            },
                            endActions = {
                                val btnBg = when {
                                    rowPlaying -> colors.error.copy(alpha = 0.16f)
                                    rowBusy -> colors.primary.copy(alpha = 0.16f)
                                    else -> colors.container8
                                }
                                val iconTint = when {
                                    rowPlaying -> colors.error
                                    rowBusy -> colors.primary
                                    rowDimmed -> colors.labelSecondary.copy(alpha = 0.45f)
                                    else -> colors.labelPrimary
                                }
                                Column(
                                    horizontalAlignment = Alignment.End,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    batteries[kind]?.let { ColorOsBatteryBadge(it) }
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(btnBg)
                                            .clickable {
                                                if (isCaseRow) {
                                                    if (caseSoundState.isPlaying || caseSoundState.isBusy) {
                                                        caseSoundPlayer.stopSound()
                                                    } else {
                                                        budSoundPlayer.stop()
                                                        caseSoundPlayer.startSound(
                                                            preferredDevice = finder.latestDeviceFor(NearbyTargetKind.CASE),
                                                            preferredMac = r.matchedMac,
                                                            fmnaState = finder.latestFmnaStateFor(NearbyTargetKind.CASE)
                                                        )
                                                    }
                                                } else if (budTarget != null) {
                                                    if (rowPlaying) {
                                                        budSoundPlayer.stop()
                                                    } else {
                                                        caseSoundPlayer.stopSound()
                                                        budSoundPlayer.toggle(budTarget)
                                                    }
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (rowBusy) {
                                            Canvas(modifier = Modifier.size(18.dp)) {
                                                drawArc(
                                                    color = colors.primary.copy(alpha = 0.25f),
                                                    startAngle = 0f,
                                                    sweepAngle = 360f,
                                                    useCenter = false,
                                                    style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                                                )
                                                drawArc(
                                                    color = colors.primary,
                                                    startAngle = pulse * 360f,
                                                    sweepAngle = 110f,
                                                    useCenter = false,
                                                    style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                                                )
                                            }
                                        } else {
                                            Icon(
                                                imageVector = if (rowPlaying) COUIIcons.Basic.Close else LocalIcons.current.SpeakerMax,
                                                contentDescription = if (rowPlaying) "Stop sound" else "Play sound on ${kind.label}",
                                                tint = iconTint,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                            },
                            bottomAction = {
                                LinearProgressIndicator(
                                    progress = rowProg,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 6.dp),
                                    height = 5.dp,
                                    colors = ProgressIndicatorDefaults.progressIndicatorColors(
                                        foregroundColor = acc,
                                        backgroundColor = colors.container12
                                    )
                                )
                            }
                        )
                    }
                }
            }
        }

        // Compact live sound feedback / safety warning banner (shown only when active or warning)
        val soundBanner: Pair<String, Boolean>? = when {
            caseSoundState.errorMessage != null -> caseSoundState.errorMessage!! to true
            budSoundState.warningMessage != null -> budSoundState.warningMessage!! to true
            caseSoundState.isPlaying || caseSoundState.isBusy ||
                caseSoundState.phase == CaseSoundPhase.REJECTED ->
                caseSoundState.userMessage?.let { it to (caseSoundState.phase == CaseSoundPhase.REJECTED) }
            budSoundState.isPlaying ->
                budSoundState.statusMessage?.let { it to false }
            else -> null
        }
        if (soundBanner != null) {
            item(key = "sound_status_banner") {
                val (msg, isWarn) = soundBanner
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = if (isWarn) "Sound Notice" else "Playing Sound",
                            titleColor = BasicComponentDefaults.titleColor(
                                color = if (isWarn) colors.error else colors.primary
                            ),
                            summary = msg
                        )
                    }
                }
            }
        }
    }
}

/**
 * Native ColorOS 17 COUI screen for "Notify When Left Behind" (no Debug/Test section).
 */
@Composable
private fun ColorOsFindMyLeftBehindScreen(
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme
    val monitor = remember(context) {
        (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
            ?: me.kavishdevar.librepods.findmy.LeftBehindMonitor(context.applicationContext)
    }

    val uiState by monitor.state.collectAsState()
    var permTick by remember { mutableStateOf(0) }
    var showAddDialog by remember { mutableStateOf(false) }
    var editingZone by remember { mutableStateOf<me.kavishdevar.librepods.findmy.SafeZone?>(null) }
    var showBgRationale by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(monitor) { monitor.refreshKeyStatus() }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permTick++
                monitor.refreshKeyStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val hasScan = remember(permTick) { monitor.hasScanPermission() }
    val hasNotif = remember(permTick) { monitor.hasNotificationPermission() }
    val hasFineLoc = remember(permTick) { monitor.hasFineLocationPermission() }
    val hasBgLoc = remember(permTick) { monitor.hasBackgroundLocationPermission() }

    val scanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }
    val fineLocLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permTick++
        if (granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !monitor.hasBackgroundLocationPermission()) {
            showBgRationale = true
        }
    }
    val bgLocLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }

    var addName by remember { mutableStateOf("Home") }
    var addRadius by remember { mutableStateOf(150f) }
    var addIncludeWifi by remember { mutableStateOf(true) }
    var editedRadius by remember(editingZone?.id) { mutableStateOf(editingZone?.radiusMeters ?: 150f) }

    CouiPage(
        title = "Notify When Left Behind",
        onBack = onClose,
        topBarStyle = CouiTopBarStyle.Large,
        overlays = {
            OverlayDialog(
                show = showBgRationale,
                title = "Background Location",
                summary = "Allow \"All the time\" location access so LibrePods can detect when you move away from your AirPods without continuous BLE scanning.",
                onDismissRequest = { showBgRationale = false }
            ) {
                DialogButtonBar(
                    negative = DialogButtonBarAction(
                        text = "Cancel",
                        onClick = { showBgRationale = false }
                    ),
                    positive = DialogButtonBarAction(
                        text = "Continue",
                        recommended = true,
                        onClick = {
                            showBgRationale = false
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                bgLocLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                            }
                        }
                    )
                )
            }

            OverlayDialog(
                show = showAddDialog,
                title = "Add Safe Zone",
                onDismissRequest = { showAddDialog = false }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    TextField(
                        value = addName,
                        onValueChange = { addName = it },
                        label = "Name",
                        singleLine = true,
                        backgroundMode = TextFieldMode.Rectangle,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Radius",
                                style = COUITheme.textStyles.bodyM,
                                color = colors.labelPrimary
                            )
                            Text(
                                text = "${addRadius.toInt()} m",
                                style = COUITheme.textStyles.bodyM,
                                fontWeight = FontWeight.Medium,
                                color = colors.labelPrimary
                            )
                        }
                        Slider(
                            value = addRadius,
                            onValueChange = { addRadius = it },
                            valueRange = 50f..500f,
                            steps = 8,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Include current Wi-Fi",
                            style = COUITheme.textStyles.bodyM,
                            color = colors.labelPrimary
                        )
                        Switch(
                            checked = addIncludeWifi,
                            onCheckedChange = { addIncludeWifi = it }
                        )
                    }
                    DialogButtonBar(
                        negative = DialogButtonBarAction(
                            text = "Cancel",
                            onClick = { showAddDialog = false }
                        ),
                        positive = DialogButtonBarAction(
                            text = "Save",
                            recommended = true,
                            onClick = {
                                showAddDialog = false
                                val chosenName = addName
                                val chosenRadius = addRadius
                                val chosenWifi = addIncludeWifi
                                scope.launch {
                                    val res = monitor.addCurrentLocationAsSafeZone(
                                        chosenName,
                                        chosenRadius,
                                        chosenWifi
                                    )
                                    statusNotice = res.fold(
                                        onSuccess = {
                                            me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                            "Added \"${it.name}\" (${it.radiusMeters.toInt()} m)"
                                        },
                                        onFailure = { "Could not get current location." }
                                    )
                                }
                            }
                        )
                    )
                }
            }

            OverlayDialog(
                show = editingZone != null,
                title = editingZone?.name ?: "Safe Zone",
                onDismissRequest = { editingZone = null }
            ) {
                val zone = editingZone
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Radius",
                                style = COUITheme.textStyles.bodyM,
                                color = colors.labelPrimary
                            )
                            Text(
                                text = "${editedRadius.toInt()} m",
                                style = COUITheme.textStyles.bodyM,
                                fontWeight = FontWeight.Medium,
                                color = colors.labelPrimary
                            )
                        }
                        Slider(
                            value = editedRadius,
                            onValueChange = { editedRadius = it },
                            valueRange = 50f..500f,
                            steps = 8,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    DialogButtonBar(
                        negative = DialogButtonBarAction(
                            text = "Remove",
                            onClick = {
                                if (zone != null) {
                                    monitor.removeSafeZone(zone.id)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                                editingZone = null
                            }
                        ),
                        positive = DialogButtonBarAction(
                            text = "Save",
                            recommended = true,
                            onClick = {
                                if (zone != null) {
                                    monitor.updateSafeZoneRadius(zone.id, editedRadius)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                                editingZone = null
                            }
                        )
                    )
                }
            }
        }
    ) {
        // Main Toggle & Alert Distance
        item(key = "lb_main") {
            val statusSummary = when (uiState.triggerStatus) {
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.DISABLED ->
                    "Alert when you leave your Charging Case or AirPods behind."
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.MISSING_KEYS ->
                    "Import Find My keys first to enable closed-case verification."
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.CONNECTED ->
                    "Connected • Anchor active"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.ARMED_EXIT_TRIGGER ->
                    "Armed (${uiState.exitRadiusMeters.toInt()} m radius)"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.VERIFYING_15S ->
                    "Verifying nearby…"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.SUPPRESSED_SAFE_ZONE ->
                    uiState.matchingSafeZoneName?.let { "Safe Zone: $it" } ?: "In Safe Zone"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.ALERTED ->
                    "Left behind alert sent"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.WAITING_FOR_ANCHOR ->
                    "Waiting for location anchor"
            }
            CouiCardSection(title = "Alerts") {
                item {
                    SwitchPreference(
                        title = "Notify When Left Behind",
                        summary = statusSummary,
                        checked = uiState.enabled,
                        enabled = true,
                        onCheckedChange = { enabled ->
                            monitor.setEnabled(enabled)
                            me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                        }
                    )
                }
                item {
                    SliderPreference(
                        title = "Alert Distance",
                        value = uiState.exitRadiusMeters,
                        onValueChange = { monitor.setExitRadiusMeters(it) },
                        onValueChangeFinished = { me.kavishdevar.librepods.utils.SettingsSavedToast.show(context) },
                        valueRange = me.kavishdevar.librepods.findmy.LeftBehindUiState.MIN_EXIT_RADIUS_METERS..
                            me.kavishdevar.librepods.findmy.LeftBehindUiState.MAX_EXIT_RADIUS_METERS,
                        valueText = "${uiState.exitRadiusMeters.toInt()} m",
                        enabled = true
                    )
                }
            }
        }

        // Permissions card (shown only when a required permission is missing)
        if (!hasScan || !hasNotif || !hasFineLoc || !hasBgLoc) {
            item(key = "lb_perms") {
                CouiCardSection(title = "Permissions Required") {
                    if (!hasScan) {
                        item {
                            BasicComponent(
                                title = "Allow Bluetooth Scan",
                                summary = "Required to verify if your AirPods are with you",
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                        scanLauncher.launch(Manifest.permission.BLUETOOTH_SCAN)
                                    }
                                }
                            )
                        }
                    }
                    if (!hasNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        item {
                            BasicComponent(
                                title = "Allow Notifications",
                                summary = "Required to show left-behind alerts",
                                onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                            )
                        }
                    }
                    if (!hasFineLoc) {
                        item {
                            BasicComponent(
                                title = "Allow Precise Location",
                                summary = "Required to detect when you leave your AirPods behind",
                                onClick = { fineLocLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) }
                            )
                        }
                    }
                    if (hasFineLoc && !hasBgLoc && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        item {
                            BasicComponent(
                                title = "Allow Background Location",
                                summary = "Allows exit detection while the screen is off",
                                onClick = { showBgRationale = true }
                            )
                        }
                    }
                }
            }
        }

        // Safe Zones
        item(key = "lb_zones") {
            CouiCardSection(title = "Safe Zones") {
                item {
                    BasicComponent(
                        title = "Add current location",
                        summary = statusNotice ?: "Suppress alerts at places like Home or Work",
                        onClick = {
                            addName = "Home"
                            addRadius = 150f
                            addIncludeWifi = true
                            showAddDialog = true
                        }
                    )
                }
                if (uiState.safeZones.isEmpty()) {
                    item {
                        BasicComponent(
                            title = "No Safe Zones",
                            summary = "Tap above to add your current location",
                            enabled = false
                        )
                    }
                } else {
                    uiState.safeZones.forEach { zone ->
                        item {
                            val sub = buildString {
                                append("${zone.radiusMeters.toInt()} m radius")
                                zone.wifiSsid?.let { append(" • Wi-Fi: $it") }
                            }
                            BasicComponent(
                                title = zone.name,
                                summary = sub,
                                onClick = {
                                    editedRadius = zone.radiusMeters
                                    editingZone = zone
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
