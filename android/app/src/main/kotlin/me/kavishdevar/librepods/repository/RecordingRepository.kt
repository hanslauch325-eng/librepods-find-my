package me.kavishdevar.librepods.repository

import android.content.Context
import android.os.Environment
import me.kavishdevar.librepods.core.data.recording.Recording
import java.io.File
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

class RecordingRepository(
    context: Context
) {
    private val recordingsDir = context.getExternalFilesDir(Environment.DIRECTORY_RECORDINGS)?: File(
        context.getExternalFilesDir(null),
        "Recordings"
    )

    fun createRecording(): Recording {
        val now = Clock.System.now()

        val uuid = Uuid.random()

        val file = File(
            recordingsDir,
            "${uuid}_${now.toEpochMilliseconds()}.wav"
        )

        return Recording(
            uuid = uuid,
            file = file,
            createdAt = now
        )
    }

    /**
     * Deletes the WAV file of a recording.
     *
     * @return `true` if the file no longer exists afterward — including if it was already
     *   missing (nothing left to delete).
     */
    fun delete(recording: Recording): Boolean =
        !recording.file.exists() || recording.file.delete()

    fun recordings(): List<Recording> =
        recordingsDir
            .listFiles { f -> f.extension == "wav" }
            ?.sortedByDescending(File::lastModified)
            ?.map { file ->
                val parsedUuid = runCatching { Uuid.parse(file.name.split("_")[0]) }.getOrElse {
                    val md5 = java.security.MessageDigest.getInstance("MD5")
                        .digest(file.name.toByteArray())
                    Uuid.fromByteArray(md5)
                }
                Recording(
                    uuid = parsedUuid,
                    file = file,
                    createdAt = Instant.fromEpochMilliseconds(file.lastModified())
                )
            }
            ?: emptyList()
}
