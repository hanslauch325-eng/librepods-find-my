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

    // Always reload when opening the screen: the list can be stale due to deletions,
    // new recordings, or external changes.
    LaunchedEffect(Unit) {
        viewModel.refreshRecordings()
    }

    // After stopping, WavWriter first patches the header sizes into the file —
    // so reload shortly afterward rather than immediately.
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

    // Keep compact: the row also holds three action buttons.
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

    // In-app playback: replaces opening an external player via an Intent.
    val player = remember { RecordingPlayer() }
    DisposableEffect(player) {
        onDispose { player.release() }
    }

    // Read duration and size once in the background so the list can display them
    // without opening files on every recomposition.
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
                            // Important: inside StyledList only use the scope function
                            // `styledListItem`. The scope collects the items and renders
                            // them later (`item { index, count -> ... }`); emitting a
                            // `StyledListItem` directly enters composition immediately
                            // and overlaps the list.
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
                                            // Deliberately not using StyledIconButton: its glass shell
                                            // layers over the icon, making Play/Share/Delete nearly
                                            // invisible. Use simple white-tinted icons with a
                                            // sufficiently large touch target instead.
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
                // Stop playback first, otherwise the player holds the file open.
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
 * Duration and size of a recording, read in the background.
 *
 * The duration comes from the WAV header (byte rate and data chunk) so the list knows it
 * without a player. If the file is still open (freshly recorded), a placeholder is stored
 * there — then [durationMs] stays 0 and the list displays `--:--`.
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
 * An action area in a recording row: large touch target, white icon.
 *
 * Intentionally a plain `Icon` instead of `StyledIconButton` — its glass background
 * draws over the content and made the icons barely visible.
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
 * Opens the system share sheet for a recording.
 *
 * The file lives in app-private storage, so it must be shared via FileProvider —
 * including read URI permission for the target app.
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
        // ClipData in addition to the EXTRA_STREAM URI: ensures the read grant
        // also applies to previews in the system share dialog.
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
