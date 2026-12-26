package me.kavishdevar.librepods.presentation.screens.apple

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledConfirmationDialog
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun RecordingScreenRoute(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?
) {
    val uiState by viewModel.uiState.collectAsState()

    // Beim Öffnen des Screens immer frisch laden: die Liste kann durch Löschen,
    // Aufnehmen oder Änderungen von außen veraltet sein.
    LaunchedEffect(Unit) {
        viewModel.refreshRecordings()
    }

    // Nach dem Stoppen patcht der WavWriter erst die Header-Größen in die Datei –
    // deshalb nicht sofort, sondern kurz danach neu einlesen.
    LaunchedEffect(uiState.state.recordingState.isRecording) {
        if (!uiState.state.recordingState.isRecording) {
            delay(1_500)
            viewModel.refreshRecordings()
        }
    }

    RecordingScreen(
        uiState = uiState,
        navigateBack = navigateBack,
        recordings = uiState.recordings,
        startRecording = viewModel::startRecording,
        stopRecording = viewModel::stopRecording,
        deleteRecording = viewModel::deleteRecording,
    )
}

@Composable
fun RecordingScreen(
    uiState: AppleUiState,
    navigateBack: (() -> Unit)?,
    recordings: List<Recording>,
    startRecording: () -> Unit,
    stopRecording: () -> Unit,
    deleteRecording: (Recording) -> Unit,
) {
    val state = uiState.state

    val locale = LocalLocale.current.platformLocale
    val datePattern = DateFormat.getBestDateTimePattern(
        locale,
        "yMMMd"
    )

    // Kompakt halten: die Zeile trägt zusätzlich drei Aktions-Buttons.
    val timePattern = DateFormat.getBestDateTimePattern(
        locale,
        "Hm"
    )

    val formatter = DateTimeFormatter.ofPattern(
        "$datePattern - $timePattern"
    )

    val context = LocalContext.current

    val history = rememberSaveable(
        saver = listSaver(
            save = { it.toList() },
            restore = { it.toMutableStateList() }
        )
    ) {
        mutableStateListOf<Float>()
    }

    LaunchedEffect(state.microphoneState.level) {
        if (!state.recordingState.isRecording) {
            history.clear()
            return@LaunchedEffect
        }

        history += state.microphoneState.level

        while (history.size > 240) {
            history.removeAt(0)
        }
    }

    // In-App-Wiedergabe: ersetzt das Öffnen eines externen Players über einen Intent.
    val player = remember { RecordingPlayer() }
    DisposableEffect(player) {
        onDispose { player.release() }
    }

    // Dauer und Größe einmalig im Hintergrund lesen, damit die Liste sie anzeigen kann,
    // ohne bei jeder Recomposition Dateien zu öffnen.
    var infos by remember { mutableStateOf<Map<String, RecordingInfo>>(emptyMap()) }
    LaunchedEffect(recordings) {
        infos = withContext(Dispatchers.IO) {
            recordings.associate { it.uuid.toString() to RecordingInfo.of(it) }
        }
    }

    val backdrop = rememberLayerBackdrop()
    val showDeleteDialog = remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Recording?>(null) }

    StyledScaffold(
        title = stringResource(R.string.recorder),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            AnimatedContent(
                targetState = state.recordingState.isRecording,
                label = "recording",
                modifier = Modifier.padding(vertical = 24.dp).weight(1f)
            ) { recording ->
                if (recording) {
                    Column(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        // AI-generated
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .fillMaxSize()
                                .weight(1f)
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerHigh,
                                    RoundedCornerShape(28.dp)
                                )
                                .padding(vertical = 24.dp)
                        ) {
                            if (history.isEmpty()) return@Canvas

                            val spacing = 2.dp.toPx()
                            val width = 3.dp.toPx()

                            val visible = ((size.width + spacing) / (width + spacing)).toInt()

                            val start = (history.size - visible).coerceAtLeast(0)

                            val centerY = size.height / 2f

                            var x = size.width - width

                            for (i in history.lastIndex downTo start) {
                                val h = history[i]
                                    .coerceIn(0f, 1f)
                                    .let { 6.dp.toPx() + it * (size.height * 0.45f) }

                                drawRoundRect(
                                    color = Color(0xFFFF4D4D),
                                    topLeft = Offset(
                                        x,
                                        centerY - h
                                    ),
                                    size = Size(
                                        width,
                                        h * 2
                                    ),
                                    cornerRadius = CornerRadius(
                                        width / 2,
                                        width / 2
                                    )
                                )

                                x -= width + spacing

                                if (x < 0f)
                                    break
                            }
                        }

                        Spacer(Modifier.height(24.dp))
                    }
                } else {
                    val scrollState = rememberScrollState()
                    Box(
                        modifier = Modifier.verticalScroll(scrollState)
                    ) {
                        if (recordings.isEmpty()) {
                            Text(
                                text = stringResource(R.string.no_recordings),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                modifier = Modifier.padding(vertical = 16.dp)
                            )
                        } else {
                            // Wichtig: innerhalb von StyledList nur die Scope-Funktion
                            // `styledListItem` verwenden. Der Scope sammelt die Items ein und
                            // rendert sie später (`item { index, count -> … }`); ein direkt
                            // emittiertes `StyledListItem` landet dagegen sofort in der
                            // Composition und überlappt die Liste.
                            StyledList(title = stringResource(R.string.recordings)) {
                                recordings.forEach { item ->
                                    val active = player.current?.uuid == item.uuid
                                    val info = infos[item.uuid.toString()]

                                    styledListItem(
                                        onClick = { player.toggle(item) },
                                        contentText = formatter.format(
                                            Instant.ofEpochMilli(item.createdAt.toEpochMilliseconds())
                                                .atZone(ZoneId.systemDefault())
                                        ),
                                        supportingText = buildString {
                                            info?.let {
                                                append(formatDuration(it.durationMs))
                                                append(" · ")
                                                append(formatSize(it.sizeBytes))
                                            }
                                            if (active) {
                                                append(" · ")
                                                append(formatDuration(player.positionMs))
                                                append(" / ")
                                                append(formatDuration(player.durationMs))
                                            }
                                            if (active && player.error != null) {
                                                append(" · ")
                                                append(player.error)
                                            }
                                        },
                                        orientation = StyledListItemOrientation.Vertical,
                                        trailingContent = {
                                            // Bewusst keine StyledIconButton: deren Glas-Hülle legt sich
                                            // über das Icon, wodurch Play/Teilen/Löschen fast unsichtbar
                                            // wurden. Hier einfache, weiß gefärbte Icons mit
                                            // ausreichend großem Touch-Ziel.
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                RecordingAction(
                                                    imageVector = if (active && player.isPlaying) {
                                                        LocalIcons.current.Pause
                                                    } else {
                                                        LocalIcons.current.Play
                                                    },
                                                    contentDescription = stringResource(
                                                        if (active && player.isPlaying) {
                                                            R.string.pause_recording
                                                        } else {
                                                            R.string.play_recording
                                                        }
                                                    ),
                                                    onClick = { player.toggle(item) }
                                                )
                                                RecordingAction(
                                                    imageVector = LocalIcons.current.Send,
                                                    contentDescription = stringResource(R.string.share_recording),
                                                    onClick = { shareRecording(context, item) }
                                                )
                                                RecordingAction(
                                                    imageVector = LocalIcons.current.Close,
                                                    contentDescription = stringResource(R.string.delete_recording),
                                                    onClick = {
                                                        pendingDelete = item
                                                        showDeleteDialog.value = true
                                                    }
                                                )
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            val canRecord = uiState.isL2capConnected || state.recordingState.isRecording
            StyledButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = canRecord,
                onClick = if (state.recordingState.isRecording) {
                    stopRecording
                } else {
                    startRecording
                }
            ) {
                Text(
                    text = when {
                        state.recordingState.isRecording -> "Stop Recording"
                        !uiState.isL2capConnected -> "Connect AirPods to Record"
                        else -> "Start Recording"
                    },
                    style = MaterialTheme.typography.labelMedium
                )
            }
            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }

    StyledConfirmationDialog(
        showDialog = showDeleteDialog,
        title = stringResource(R.string.delete_recording_title),
        message = stringResource(R.string.delete_recording_message),
        confirmText = stringResource(R.string.delete_recording),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            pendingDelete?.let { item ->
                // Erst die Wiedergabe stoppen, sonst hält der Player die Datei.
                player.stopIfPlaying(item)
                deleteRecording(item)
            }
            pendingDelete = null
            showDeleteDialog.value = false
        },
        onDismiss = {
            pendingDelete = null
            showDeleteDialog.value = false
        },
        backdrop = backdrop
    )
}

/**
 * Dauer und Größe einer Aufnahme, im Hintergrund gelesen.
 *
 * Die Dauer kommt aus dem WAV-Header (Byte-Rate und Data-Chunk), damit die Liste sie ohne
 * Player kennt. Ist die Datei noch offen (frisch aufgenommen), steht dort ein Platzhalter –
 * dann bleibt [durationMs] 0 und die Liste zeigt `--:--`.
 */
private data class RecordingInfo(
    val durationMs: Long,
    val sizeBytes: Long
) {
    companion object {
        fun of(recording: Recording): RecordingInfo {
            val file = recording.file
            val size = file.length()

            val duration = runCatching {
                file.inputStream().use { input ->
                    val header = ByteArray(44)
                    if (input.read(header) < 44) return@use 0L

                    fun le32(offset: Int): Long =
                        (header[offset].toLong() and 0xFF) or
                            ((header[offset + 1].toLong() and 0xFF) shl 8) or
                            ((header[offset + 2].toLong() and 0xFF) shl 16) or
                            ((header[offset + 3].toLong() and 0xFF) shl 24)

                    val byteRate = le32(28)
                    val dataSize = le32(40)
                    if (byteRate <= 0L || dataSize <= 0L) 0L else dataSize * 1000L / byteRate
                }
            }.getOrDefault(0L)

            return RecordingInfo(duration, size)
        }
    }
}

/**
 * Eine Aktionsfläche in einer Aufnahme-Zeile: großes Touch-Ziel, weißes Symbol.
 *
 * Absichtlich ein einfaches `Icon` statt `StyledIconButton` – dessen Glas-Hintergrund
 * zeichnet über den Inhalt und machte die Symbole kaum sichtbar.
 */
@Composable
private fun RecordingAction(
    imageVector: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    Icon(
        imageVector = imageVector,
        contentDescription = contentDescription,
        tint = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(10.dp)
    )
}

/**
 * Öffnet den System-Teilen-Dialog für eine Aufnahme.
 *
 * Die Datei liegt im app-eigenen Verzeichnis, deshalb muss sie über den FileProvider
 * freigegeben werden – inklusive Lese-URI-Berechtigung für die Ziel-App.
 */
private fun shareRecording(context: Context, recording: Recording) {
    val uri = runCatching {
        FileProvider.getUriForFile(
            context,
            "${BuildConfig.APPLICATION_ID}.provider",
            recording.file
        )
    }.getOrNull() ?: return

    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "audio/wav"
        putExtra(Intent.EXTRA_STREAM, uri)
        // ClipData zusätzlich zur EXTRA_STREAM-URI: damit gilt die Lese-Freigabe
        // auch für Vorschauen im System-Teilen-Dialog.
        clipData = ClipData.newRawUri(recording.file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    context.startActivity(Intent.createChooser(intent, null))
}

private fun formatDuration(ms: Long): String {
    if (ms <= 0L) return "--:--"
    val totalSeconds = ms / 1000
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1024f / 1024f)
    bytes >= 1024L -> "%d kB".format(bytes / 1024)
    else -> "$bytes B"
}
