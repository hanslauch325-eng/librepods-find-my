package me.kavishdevar.librepods.audio.virtualmic

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException

/** One anonymous PCM ring per central VoIP capture. No filesystem path is supplied by the caller. */
class VoipRingProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (Binder.getCallingUid() != 1002 || uri != URI || mode != "r") {
            throw SecurityException("Bluetooth read access only")
        }
        return synchronized(Companion) {
            reader?.let { ParcelFileDescriptor.dup(it.fileDescriptor) }
                ?: throw FileNotFoundException("No active VoIP stream")
        }
    }

    // Only system_server can attest to the active recording UID. Never
    // persist the signal: a missed stop or process death expires on its own.
    override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
        return when (method) {
            UPDATE_MEDIA_CALL -> {
                check(Binder.getCallingUid() == android.os.Process.SYSTEM_UID)
                val now = android.os.SystemClock.elapsedRealtime()
                mediaUntil = (extras?.getLong("until") ?: 0L).coerceIn(0L, now + 1500L)
                android.os.Bundle.EMPTY
            }
            READ_MEDIA_CALL -> {
                check(Binder.getCallingUid() == 1002)
                android.os.Bundle().apply { putBoolean("active", mediaCallActive()) }
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        const val UPDATE_MEDIA_CALL = "updateMediaCall"
        const val READ_MEDIA_CALL = "readMediaCall"
        @Volatile private var mediaUntil = 0L
        fun mediaCallActive() = android.os.SystemClock.elapsedRealtime() < mediaUntil

        val URI: Uri = Uri.parse("content://${VirtualMicIpc.TARGET_PACKAGE}.voipring/active")
        private var reader: ParcelFileDescriptor? = null

        @android.annotation.TargetApi(31)
        @Synchronized
        internal fun createWriter(): VirtualMicRingWriter {
            val raw = Os.memfd_create("LibrePodsVoip", OsConstants.MFD_CLOEXEC)
            val writeFd = try { ParcelFileDescriptor.dup(raw) } finally { Os.close(raw) }
            try {
                val readFd = ParcelFileDescriptor.open(
                    File("/proc/self/fd/${writeFd.fd}"), ParcelFileDescriptor.MODE_READ_ONLY
                )
                try {
                    val writer = VirtualMicRingWriter(writeFd, 48000, 1) {
                        synchronized(Companion) {
                            if (reader === readFd) reader = null
                            readFd.close()
                        }
                    }
                    reader = readFd
                    return writer
                } catch (e: Throwable) {
                    readFd.close()
                    throw e
                }
            } catch (e: Throwable) {
                writeFd.close()
                throw e
            }
        }
    }
}
