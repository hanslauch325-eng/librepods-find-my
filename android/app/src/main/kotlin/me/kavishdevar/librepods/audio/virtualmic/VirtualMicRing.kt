package me.kavishdevar.librepods.audio.virtualmic

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Single-writer / multi-reader PCM ring buffer stored in a plain file.
 *
 * The file is a libxposed "remote file": LibrePods (the module app) writes it through
 * XposedService.openRemoteFile(), hooked processes read it through XposedModule.openRemoteFile().
 * That way no ContentProvider/Binder/socket has to be reachable from the hooked app, and only
 * processes the module is injected into can see the data.
 *
 * Content is 16 bit little-endian PCM, interleaved, at the rate/channel count given in the header.
 *
 * Layout (little endian):
 *   0   int   magic
 *   4   int   version
 *   8   int   sample rate
 *   12  int   channels
 *   16  long  total bytes written (A)
 *   24  long  elapsedRealtimeNanos of last write, 0 = writer idle
 *   32  long  total bytes written (B), equals A when the header was read consistently
 *   64  ...   ring data (RING_SIZE bytes)
 */
object VirtualMicRing {
    const val FILE_NAME = "virtual_mic.ring"

    const val MAGIC = 0x4C504D31 // "LPM1"
    const val VERSION = 1

    const val HEADER_SIZE = 64
    const val RING_SIZE = 1 shl 20 // 1 MiB, ~10 s of 48 kHz mono 16 bit
    const val TOTAL_SIZE = HEADER_SIZE + RING_SIZE

    const val OFF_MAGIC = 0
    const val OFF_VERSION = 4
    const val OFF_RATE = 8
    const val OFF_CHANNELS = 12
    const val OFF_SEQ_A = 16
    const val OFF_TIME = 24
    const val OFF_SEQ_B = 32

    /** The writer is considered gone when it did not write for this long. */
    const val LIVE_TIMEOUT_MS = 3000L

    /** Data kept back at session start so short Bluetooth jitter does not cause underruns. */
    const val PREBUFFER_MS = 80
}

private fun FileChannel.writeFully(buffer: ByteBuffer, position: Long) {
    val start = buffer.position()
    while (buffer.hasRemaining()) {
        write(buffer, position + (buffer.position() - start))
    }
}

private fun FileChannel.readFully(buffer: ByteBuffer, position: Long): Boolean {
    val start = buffer.position()
    while (buffer.hasRemaining()) {
        val n = read(buffer, position + (buffer.position() - start))
        if (n <= 0) return false
    }
    return true
}

class VirtualMicRingWriter(
    pfd: ParcelFileDescriptor,
    sampleRate: Int,
    channels: Int,
    private val onClosed: (() -> Unit)? = null
) : AutoCloseable {
    private val stream = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
    private val channel: FileChannel = stream.channel
    private val live = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)

    private var total = 0L

    @Volatile
    var sampleRate: Int = sampleRate
        private set

    @Volatile
    var channels: Int = channels
        private set

    init {
        writeHeader()
        // make sure the file has its full size so readers never run into EOF
        channel.writeFully(ByteBuffer.wrap(byteArrayOf(0)), (VirtualMicRing.TOTAL_SIZE - 1).toLong())
    }

    private fun writeHeader() {
        val header = ByteBuffer.allocate(VirtualMicRing.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(VirtualMicRing.MAGIC)
        header.putInt(VirtualMicRing.VERSION)
        header.putInt(sampleRate)
        header.putInt(channels)
        header.position(0)
        channel.writeFully(header, 0)
        publish(0L)
    }

    /** Called when the decoder reports a different format than the one the ring was opened with. */
    @Synchronized
    fun updateFormat(sampleRate: Int, channels: Int) {
        if (sampleRate == this.sampleRate && channels == this.channels) return
        this.sampleRate = sampleRate
        this.channels = channels
        writeHeader()
    }

    private var diagBytesSinceCheck = 0L
    private var diagWallClockStartMs = 0L

    companion object {
        const val MIC_GAIN = 3.0f
    }

    private fun applyGain(pcm: ByteArray, length: Int): ByteArray {
        val output = ByteArray(length)
        val threshold = 26214f
        var i = 0
        while (i + 1 < length) {
            val sample = (((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort()).toFloat()
            var boosted = sample * MIC_GAIN
            val magnitude = kotlin.math.abs(boosted)
            if (magnitude > threshold) {
                val over = magnitude - threshold
                val compressed = threshold + over / (1f + over / threshold)
                boosted = if (boosted < 0f) -compressed else compressed
            }
            val value = boosted.toInt().coerceIn(-32768, 32767)
            output[i] = value.toByte()
            output[i + 1] = (value shr 8).toByte()
            i += 2
        }
        if (length % 2 != 0) output[length - 1] = pcm[length - 1]
        return output
    }

    @Synchronized
    fun append(pcm: ByteArray, length: Int = pcm.size) {
        val gainedPcm = applyGain(pcm, length)
        var written = 0
        while (written < length) {
            val ringPos = (total % VirtualMicRing.RING_SIZE).toInt()
            val chunk = minOf(length - written, VirtualMicRing.RING_SIZE - ringPos)
            channel.writeFully(
                ByteBuffer.wrap(gainedPcm, written, chunk),
                (VirtualMicRing.HEADER_SIZE + ringPos).toLong()
            )
            written += chunk
            total += chunk
        }
        publish(SystemClock.elapsedRealtimeNanos())
        checkRealTimeRate(length)
    }

    private fun checkRealTimeRate(justAppended: Int) {
        val now = SystemClock.elapsedRealtime()
        if (diagWallClockStartMs == 0L) {
            diagWallClockStartMs = now
            diagBytesSinceCheck = 0
        }
        diagBytesSinceCheck += justAppended
        val elapsedMs = now - diagWallClockStartMs
        if (elapsedMs >= 3000) {
            val frameSize = 2 * channels.coerceAtLeast(1)
            val declaredSeconds = (diagBytesSinceCheck / frameSize).toDouble() / sampleRate
            val realSeconds = elapsedMs / 1000.0
            val ratio = declaredSeconds / realSeconds
            android.util.Log.w(
                "VirtualMicRingWriter",
                "REALTIME CHECK (writer/AACP side): ${"%.2f".format(declaredSeconds)}s of audio " +
                    "at the declared $sampleRate Hz arrived in ${"%.2f".format(realSeconds)}s real " +
                    "time -> ${"%.3f".format(ratio)}x speed " +
                    if (ratio < 0.9 || ratio > 1.1) {
                        "<<< the AACP stream itself is not real-time at $sampleRate Hz, " +
                            "the true rate is roughly ${(sampleRate * ratio).toInt()} Hz"
                    } else {
                        "(normal, look at the per-app resampler instead)"
                    }
            )
            diagWallClockStartMs = now
            diagBytesSinceCheck = 0
        }
    }

    @Synchronized
    fun markIdle() = publish(0L)

    private fun publish(timeNanos: Long) {
        live.clear()
        live.putLong(total)
        live.putLong(timeNanos)
        live.putLong(total)
        live.flip()
        channel.writeFully(live, VirtualMicRing.OFF_SEQ_A.toLong())
    }

    @Synchronized
    override fun close() {
        try {
            publish(0L)
        } catch (_: Exception) {
        }
        try {
            stream.close()
        } finally {
            onClosed?.invoke()
        }
    }
}

class VirtualMicRingReader(pfd: ParcelFileDescriptor) : AutoCloseable {
    private val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
    private val channel: FileChannel = stream.channel
    private val header = ByteBuffer.allocate(VirtualMicRing.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)

    @Volatile
    var sampleRate: Int = 0
        private set

    @Volatile
    var channels: Int = 1
        private set

    private var readPos = -1L

    class Snapshot(val total: Long, val timeNanos: Long)

    fun snapshot(): Snapshot? {
        repeat(4) {
            header.clear()
            if (!channel.readFully(header, 0)) return null
            header.flip()

            if (header.getInt(VirtualMicRing.OFF_MAGIC) != VirtualMicRing.MAGIC) return null

            val a = header.getLong(VirtualMicRing.OFF_SEQ_A)
            val time = header.getLong(VirtualMicRing.OFF_TIME)
            val b = header.getLong(VirtualMicRing.OFF_SEQ_B)

            if (a == b) {
                sampleRate = header.getInt(VirtualMicRing.OFF_RATE)
                channels = header.getInt(VirtualMicRing.OFF_CHANNELS).coerceAtLeast(1)
                return Snapshot(a, time)
            }
        }
        return null
    }

    fun isLive(): Boolean {
        val s = snapshot() ?: return false
        if (s.timeNanos == 0L || sampleRate <= 0) return false
        val ageMs = (SystemClock.elapsedRealtimeNanos() - s.timeNanos) / 1_000_000
        return ageMs in 0..VirtualMicRing.LIVE_TIMEOUT_MS
    }

    /** Forget the read position, the next read starts near the newest data again. */
    fun resetPosition() {
        readPos = -1L
    }

    private fun prebufferBytes(frameSize: Int): Long {
        val frames = sampleRate.toLong() * VirtualMicRing.PREBUFFER_MS / 1000
        return frames * frameSize
    }

    /**
     * Copies up to [length] bytes of PCM into [dst]. Returns 0 if nothing is available.
     * The returned byte count is always a multiple of the frame size (2 * channels).
     */
    fun read(dst: ByteArray, offset: Int, length: Int): Int {
        val s = snapshot() ?: return 0
        val frameSize = 2 * channels
        val prebuffer = prebufferBytes(frameSize)

        // new session, writer restarted (counter went backwards) or we were lapped by the writer
        if (readPos < 0 || s.total < readPos || s.total - readPos > VirtualMicRing.RING_SIZE - 4096) {
            readPos = (s.total - prebuffer).coerceAtLeast(0L)
            readPos -= readPos % frameSize
        }

        val available = s.total - readPos
        val n = (minOf(available, length.toLong()).toInt() / frameSize) * frameSize
        if (n <= 0) return 0

        var copied = 0
        while (copied < n) {
            val ringPos = ((readPos + copied) % VirtualMicRing.RING_SIZE).toInt()
            val chunk = minOf(n - copied, VirtualMicRing.RING_SIZE - ringPos)
            val buffer = ByteBuffer.wrap(dst, offset + copied, chunk)
            if (!channel.readFully(buffer, (VirtualMicRing.HEADER_SIZE + ringPos).toLong())) return 0
            copied += chunk
        }

        // the writer may have overwritten what we just copied
        val after = snapshot()
        if (after != null && after.total - readPos > VirtualMicRing.RING_SIZE) {
            readPos = (after.total - prebuffer).coerceAtLeast(0L)
            readPos -= readPos % frameSize
            return 0
        }

        readPos += n
        return n
    }

    override fun close() {
        try {
            stream.close()
        } catch (_: Exception) {
        }
    }
}
