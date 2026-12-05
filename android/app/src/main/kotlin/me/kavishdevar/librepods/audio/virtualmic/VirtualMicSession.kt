package me.kavishdevar.librepods.audio.virtualmic

import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

/**
 * One consumer (one AudioRecord of a hooked app) of the virtual microphone.
 *
 * Reads the 16 bit PCM from the ring and converts it to what the app asked for:
 * sample rate (box filter for integer downsampling, linear interpolation otherwise),
 * channel count (mono is duplicated) and encoding (PCM16 / float).
 *
 * Runs inside the hooked app's process.
 */
class VirtualMicSession(
    private val reader: VirtualMicRingReader,
    private val dstRate: Int,
    private val dstChannels: Int
) : AutoCloseable {

    companion object {
        /** A blocking read that gets no data for this long is completed with silence. */
        private const val STALL_TIMEOUT_MS = 200L
        private const val POLL_SLEEP_MS = 2L

        /** Length of the fade-out in [fadeToSilence], in frames of the destination rate. */
        private const val FADE_FRAMES = 32
    }

    private var srcRate = 0
    private var step = 1.0
    private var decimate = 1

    private var buf = ShortArray(8192)
    private var bufLen = 0
    private var pos = 0.0

    private val pullBuf = ByteArray(4096)

    private var wasLive = false

    /** True while LibrePods is feeding the ring. Resets internal state when it becomes live again. */
    fun isLive(): Boolean {
        val live = reader.isLive()
        if (live && !wasLive) {
            reader.resetPosition()
            bufLen = 0
            pos = 0.0
        }
        wasLive = live
        return live
    }

    private fun configure(rate: Int) {
        srcRate = rate
        step = rate.toDouble() / dstRate
        decimate = if (rate % dstRate == 0 && rate / dstRate >= 2) rate / dstRate else 1
        bufLen = 0
        pos = 0.0
        android.util.Log.w(
            "VirtualMicSession",
            "configure(): srcRate(ring)=$rate dstRate(app)=$dstRate dstChannels=$dstChannels " +
                "-> step=$step (if this is not ~1.0, 2.0, 3.0, ... but something like 1.5 or 0.5, " +
                "that exact ratio is the bug - report it)"
        )
    }

    /** Pulls new source samples (first channel only) into [buf]. Returns the number of samples. */
    /** Pulls new source samples into [buf]. Averages stereo channels down to mono. Returns the number of frames. */
    private fun pull(): Int {
        val bytes = reader.read(pullBuf, 0, pullBuf.size)

        val rate = reader.sampleRate
        if (rate > 0 && rate != srcRate) configure(rate)

        if (bytes <= 0 || srcRate <= 0) return 0

        val ch = maxOf(1, reader.channels)
        val frameSize = 2 * ch
        val frames = bytes / frameSize

        if (bufLen + frames > buf.size) {
            buf = buf.copyOf(maxOf(buf.size * 2, bufLen + frames))
        }

        val shortBuf = ByteBuffer.wrap(pullBuf, 0, bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

        if (ch == 1) {
            shortBuf.get(buf, bufLen, frames)
        } else {
            for (i in 0 until frames) {
                val left = shortBuf.get().toInt()
                val right = shortBuf.get().toInt()
                buf[bufLen + i] = ((left + right) / 2).toShort()
            }
        }

        bufLen += frames
        return frames
    }

    private fun consume(count: Int) {
        if (count <= 0) return
        val c = minOf(count, bufLen)
        System.arraycopy(buf, c, buf, 0, bufLen - c)
        bufLen -= c
    }

    /** Converts buffered source samples into output frames. Returns the number of frames written. */
    private fun produce(out: ShortArray, outOffset: Int, maxFrames: Int): Int {
        if (srcRate <= 0) return 0
        var n = 0

        while (n < maxFrames) {
            val i = pos.toInt()
            if (i + 1 >= bufLen) break
            val frac = pos - i
            val sample = (buf[i] + (buf[i + 1] - buf[i]) * frac).toInt().toShort()
            for (c in 0 until dstChannels) {
                out[outOffset + n * dstChannels + c] = sample
            }
            pos += step
            n++
        }

        val consumed = minOf(pos.toInt(), bufLen)
        if (consumed > 0) {
            consume(consumed)
            pos -= consumed
        }
        return n
    }

    /**
     * Fills [frames] interleaved frames into [out] starting at [offset] (in shorts).
     * Blocking reads wait for the Bluetooth stream and finish with silence after a stall;
     * non-blocking reads return what is available.
     */
    private var diagProducedFrames = 0L
    private var diagWallClockStartMs = 0L

    private fun readFrames(out: ShortArray, offset: Int, frames: Int, blocking: Boolean): Int {
        var produced = 0
        var idleSince = 0L

        while (produced < frames) {
            produced += produce(out, offset + produced * dstChannels, frames - produced)
            if (produced >= frames) break

            if (pull() > 0) {
                idleSince = 0L
                continue
            }

            if (!blocking) break

            val now = SystemClock.elapsedRealtime()
            if (idleSince == 0L) idleSince = now
            if (now - idleSince > STALL_TIMEOUT_MS) {
                fadeToSilence(out, offset, produced, frames)
                produced = frames
                break
            }
            SystemClock.sleep(POLL_SLEEP_MS)
        }
        checkRealTimeRate(produced)
        return produced
    }

    private fun checkRealTimeRate(justProduced: Int) {
        if (justProduced <= 0 || dstRate <= 0) return
        val now = SystemClock.elapsedRealtime()
        if (diagWallClockStartMs == 0L) {
            diagWallClockStartMs = now
            diagProducedFrames = 0
        }
        diagProducedFrames += justProduced
        val elapsedMs = now - diagWallClockStartMs
        if (elapsedMs >= 3000) {
            val outputSeconds = diagProducedFrames.toDouble() / dstRate
            val realSeconds = elapsedMs / 1000.0
            val ratio = outputSeconds / realSeconds
            android.util.Log.w(
                "VirtualMicSession",
                "REALTIME CHECK: produced ${"%.2f".format(outputSeconds)}s of audio in " +
                    "${"%.2f".format(realSeconds)}s real time -> ${"%.3f".format(ratio)}x speed " +
                    "(srcRate=$srcRate dstRate=$dstRate step=$step) " +
                    if (ratio < 0.9 || ratio > 1.1) {
                        "<<< BUG IS HERE, this is producing audio in slow/fast motion"
                    } else {
                        "(normal, the bug must be downstream of this class)"
                    }
            )
            diagWallClockStartMs = now
            diagProducedFrames = 0
        }
    }

    /**
     * Ramps linearly from the last real sample of each channel down to zero over
     * [FADE_FRAMES] frames instead of cutting to silence immediately. An abrupt jump to zero
     * is a sharp edge in the waveform, i.e. a click; downstream speech codecs can turn a
     * train of these into exactly the harsh, buzzy artifacts a stalled Bluetooth link produces.
     */
    private val comfortNoiseRandom = java.util.Random()
    private var underrunCount = 0L
    private var underrunLogAtMs = 0L

    private fun comfortNoiseSample(): Short = (comfortNoiseRandom.nextInt(81) - 40).toShort()

    private fun fadeToSilence(out: ShortArray, offset: Int, produced: Int, frames: Int) {
        underrunCount++
        val now = SystemClock.elapsedRealtime()
        if (underrunLogAtMs == 0L) underrunLogAtMs = now
        if (now - underrunLogAtMs >= 5000) {
            android.util.Log.w("VirtualMicSession", "$underrunCount underrun(s) in the last ${(now - underrunLogAtMs) / 1000}s")
            underrunCount = 0
            underrunLogAtMs = now
        }
        val fade = minOf(FADE_FRAMES, frames - produced)
        for (c in 0 until dstChannels) {
            val lastIdx = offset + (produced - 1).coerceAtLeast(0) * dstChannels + c
            val last = if (produced > 0) out[lastIdx] else 0
            for (f in 0 until fade) {
                val gain = 1f - (f + 1f) / fade
                out[offset + (produced + f) * dstChannels + c] =
                    (last * gain + comfortNoiseSample() * (f + 1f) / fade).toInt().toShort()
            }
        }
        for (i in (offset + (produced + fade) * dstChannels) until (offset + frames * dstChannels)) {
            out[i] = comfortNoiseSample()
        }
    }

    // --- AudioRecord.read() flavours, return values follow AudioRecord's conventions ---

    fun readShorts(dst: ShortArray, offsetInShorts: Int, sizeInShorts: Int, blocking: Boolean): Int {
        val frames = sizeInShorts / dstChannels
        return readFrames(dst, offsetInShorts, frames, blocking) * dstChannels
    }

    fun readBytes16(dst: ByteArray, offsetInBytes: Int, sizeInBytes: Int, blocking: Boolean): Int {
        val frames = sizeInBytes / (2 * dstChannels)
        val tmp = ShortArray(frames * dstChannels)
        val n = readFrames(tmp, 0, frames, blocking) * dstChannels
        for (i in 0 until n) {
            dst[offsetInBytes + 2 * i] = tmp[i].toByte()
            dst[offsetInBytes + 2 * i + 1] = (tmp[i].toInt() shr 8).toByte()
        }
        return n * 2
    }

    fun readFloats(dst: FloatArray, offsetInFloats: Int, sizeInFloats: Int, blocking: Boolean): Int {
        val frames = sizeInFloats / dstChannels
        val tmp = ShortArray(frames * dstChannels)
        val n = readFrames(tmp, 0, frames, blocking) * dstChannels
        for (i in 0 until n) dst[offsetInFloats + i] = tmp[i] / 32768f
        return n
    }

    /** [floatEncoding] selects PCM_FLOAT instead of PCM_16BIT. advances buffer position appropriately. */
    fun readBuffer(buffer: ByteBuffer, sizeInBytes: Int, floatEncoding: Boolean, blocking: Boolean): Int {
        val bytesPerSample = if (floatEncoding) 4 else 2
        val maxBytes = minOf(sizeInBytes, buffer.remaining())
        val frames = maxBytes / (bytesPerSample * dstChannels)
        val tmp = ShortArray(frames * dstChannels)
        val n = readFrames(tmp, 0, frames, blocking) * dstChannels

        val target = buffer.duplicate().order(ByteOrder.nativeOrder())
        target.position(buffer.position())
        for (i in 0 until n) {
            if (floatEncoding) {
                target.putFloat(tmp[i] / 32768f)
            } else {
                target.putShort(tmp[i])
            }
        }
        buffer.position(target.position())
        return n * bytesPerSample
    }

    override fun close() = reader.close()
}
