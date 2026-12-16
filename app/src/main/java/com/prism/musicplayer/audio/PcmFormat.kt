package com.prism.musicplayer.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * How a decoded song is stored on the phone so the scratch engine can read it quickly.
 *
 * A file is a 12-byte header (the marker "PCM1", the sample rate, the number of frames) followed by the
 * sound itself as 16-bit stereo, left then right, little-endian. No Android code in here, so it can be
 * tested on a normal computer (tools/scratch-test/run.sh).
 */
object PcmFormat {
    private const val MAGIC = 0x50434D31 // "PCM1"
    const val HEADER_BYTES = 12
    const val BYTES_PER_FRAME = 4

    class Header(val sampleRate: Int, val frames: Int)

    fun header(sampleRate: Int, frames: Int): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC).putInt(sampleRate).putInt(frames).array()

    /**
     * Reads a header. Returns null if the file is not one of ours, or is cut short (for example because
     * the phone ran out of space or the app was closed while it was being written), so a bad file is never played.
     */
    fun parseHeader(bytes: ByteArray, fileLength: Long): Header? {
        if (bytes.size < HEADER_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buffer.int != MAGIC) return null
        val rate = buffer.int
        val frames = buffer.int
        if (rate !in 8000..192000 || frames <= 0) return null
        if (fileLength != HEADER_BYTES + frames.toLong() * BYTES_PER_FRAME) return null
        return Header(rate, frames)
    }

    /** Turns decoded 16-bit sound with any number of channels into stereo. Mono is copied to both sides; surround keeps front left and right. */
    fun toStereo(input: ShortArray, frames: Int, channels: Int, out: ShortArray) {
        if (channels <= 0) return
        for (f in 0 until frames) {
            if (channels == 1) {
                out[f * 2] = input[f]
                out[f * 2 + 1] = input[f]
            } else {
                out[f * 2] = input[f * channels]
                out[f * 2 + 1] = input[f * channels + 1]
            }
        }
    }

    // The numbers Android's AudioFormat uses for the ways a decoder can hand out sound.
    const val ENC_16BIT = 2
    const val ENC_FLOAT = 4
    const val ENC_24BIT_PACKED = 21
    const val ENC_32BIT = 22

    /**
     * Turns the sound left in [buffer] (from its position to its limit, little-endian) into floats (-1..1), one per sample, all channels interleaved.
     * [encoding] says how the sound is stored. Returns how many samples were written to [out], or -1 for a way of storing sound we can't read
     * (better to stop than to turn it into noise). [out] must be big enough.
     */
    fun toFloats(buffer: ByteBuffer, encoding: Int, out: FloatArray): Int {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        when (encoding) {
            ENC_16BIT -> {
                val n = buffer.remaining() / 2
                for (i in 0 until n) out[i] = buffer.getShort(buffer.position() + i * 2) / 32768f
                return n
            }
            ENC_FLOAT -> {
                val n = buffer.remaining() / 4
                for (i in 0 until n) out[i] = buffer.getFloat(buffer.position() + i * 4)
                return n
            }
            ENC_24BIT_PACKED -> {
                val n = buffer.remaining() / 3
                for (i in 0 until n) {
                    val p = buffer.position() + i * 3
                    val v = (buffer.get(p).toInt() and 0xFF) or ((buffer.get(p + 1).toInt() and 0xFF) shl 8) or (buffer.get(p + 2).toInt() shl 16)
                    out[i] = v / 8388608f
                }
                return n
            }
            ENC_32BIT -> {
                val n = buffer.remaining() / 4
                for (i in 0 until n) out[i] = (buffer.getInt(buffer.position() + i * 4) / 2147483648.0).toFloat()
                return n
            }
            else -> return -1
        }
    }

    /** Stereo floats (-1..1) from 16-bit sound with any number of channels. 16-bit values divide by 32768, so they come back exactly when multiplied again. */
    fun toStereoFloat(input: ShortArray, frames: Int, channels: Int, out: FloatArray) {
        if (channels <= 0) return
        for (f in 0 until frames) {
            val l = input[f * channels] / 32768f
            out[f * 2] = l
            out[f * 2 + 1] = if (channels == 1) l else input[f * channels + 1] / 32768f
        }
    }

    /** Stereo floats from floating-point sound with any number of channels (surround keeps front left and right). */
    fun toStereoFloat(input: FloatArray, frames: Int, channels: Int, out: FloatArray) {
        if (channels <= 0) return
        for (f in 0 until frames) {
            val l = input[f * channels]
            out[f * 2] = l
            out[f * 2 + 1] = if (channels == 1) l else input[f * channels + 1]
        }
    }

    /** Same, for decoders that give floating-point sound (-1..1). */
    fun toStereo(input: FloatArray, frames: Int, channels: Int, out: ShortArray) {
        if (channels <= 0) return
        for (f in 0 until frames) {
            val l = input[f * channels]
            val r = if (channels == 1) l else input[f * channels + 1]
            out[f * 2] = (l * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            out[f * 2 + 1] = (r * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }
}
