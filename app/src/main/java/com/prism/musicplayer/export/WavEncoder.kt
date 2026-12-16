package com.prism.musicplayer.export

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes a stereo WAV file: 16-bit or 24-bit whole numbers, or 32-bit floating point.
 * 16 and 24-bit values are the float multiplied by 32768 or 8388608 and rounded, so a 16-bit song
 * that was turned into floats by dividing by 32768 comes back exactly the same.
 */
class WavEncoder(private val file: File, private val sampleRate: Int, format: ExportFormat) : AudioEncoder {

    private val bits = when (format) {
        ExportFormat.WAV_16 -> 16
        ExportFormat.WAV_24 -> 24
        ExportFormat.WAV_32F -> 32
        else -> throw IllegalArgumentException("not a WAV format: $format")
    }
    private val isFloat = format == ExportFormat.WAV_32F
    private val headerBytes = if (isFloat) 58 else 44 // float files also carry a "fact" chunk
    private val raf = RandomAccessFile(file, "rw").also {
        it.setLength(0)
        it.write(ByteArray(headerBytes)) // filled in when the length is known
    }
    private var dataBytes = 0L
    private var buffer = ByteArray(0)

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        val count = frames * 2
        val bytes = count * (bits / 8)
        if (dataBytes + bytes > MAX_DATA_BYTES) throw IOException("Too long for a WAV file")
        if (buffer.size < bytes) buffer = ByteArray(bytes)
        var o = 0
        for (i in offset * 2 until offset * 2 + count) {
            val x = samples[i]
            when (bits) {
                16 -> {
                    val v = Math.round(x * 32768f).coerceIn(-32768, 32767)
                    buffer[o++] = v.toByte()
                    buffer[o++] = (v shr 8).toByte()
                }
                24 -> {
                    val v = Math.round(x * 8388608f).coerceIn(-8388608, 8388607)
                    buffer[o++] = v.toByte()
                    buffer[o++] = (v shr 8).toByte()
                    buffer[o++] = (v shr 16).toByte()
                }
                else -> {
                    val v = java.lang.Float.floatToRawIntBits(if (x.isNaN()) 0f else x)
                    buffer[o++] = v.toByte()
                    buffer[o++] = (v shr 8).toByte()
                    buffer[o++] = (v shr 16).toByte()
                    buffer[o++] = (v shr 24).toByte()
                }
            }
        }
        raf.write(buffer, 0, bytes)
        dataBytes += bytes
    }

    override fun finish() {
        raf.seek(0)
        raf.write(header())
        raf.close()
    }

    override fun abort() {
        try {
            raf.close()
        } finally {
            file.delete()
        }
    }

    private fun header(): ByteArray {
        val blockAlign = 2 * bits / 8
        val b = ByteBuffer.allocate(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt((headerBytes - 8 + dataBytes).toInt())
        b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(if (isFloat) 18 else 16)
        b.putShort(if (isFloat) 3 else 1).putShort(2).putInt(sampleRate)
        b.putInt(sampleRate * blockAlign).putShort(blockAlign.toShort()).putShort(bits.toShort())
        if (isFloat) {
            b.putShort(0) // no extra format bytes
            b.put("fact".toByteArray()).putInt(4).putInt((dataBytes / blockAlign).toInt())
        }
        b.put("data".toByteArray()).putInt(dataBytes.toInt())
        return b.array()
    }

    private companion object {
        /** A WAV file stores its length in 32 bits. */
        const val MAX_DATA_BYTES = 0xFFFF_FFFFL - 100
    }
}
