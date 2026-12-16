package com.prism.musicplayer.export

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** The LAME MP3 encoder (C code in app/src/main/cpp). */
object Lame {
    init {
        System.loadLibrary("prismlame")
    }

    @JvmStatic external fun open(inRate: Int, outRate: Int, kbps: Int): Long
    @JvmStatic external fun encode(handle: Long, pcm: FloatArray, offset: Int, frames: Int, out: ByteArray): Int
    @JvmStatic external fun flush(handle: Long, out: ByteArray): Int
    @JvmStatic external fun tag(handle: Long, out: ByteArray): Int
    @JvmStatic external fun close(handle: Long)
}

/** Writes a constant-bitrate stereo MP3 file. */
class Mp3Encoder(private val file: File, sampleRate: Int, kbps: Int) : AudioEncoder {

    private val outRate = ExportPlan.mp3OutRate(sampleRate)
    // a low-rate song is converted up, which makes more output per input frame
    private val growth = maxOf(1.0, outRate.toDouble() / sampleRate)
    private val handle = Lame.open(sampleRate, outRate, kbps)
        .also { if (it == 0L) throw IOException("The MP3 encoder could not start") }
    private val raf = RandomAccessFile(file, "rw").also { it.setLength(0) }
    private var buffer = ByteArray(0)
    private var closed = false

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        // LAME's rule for the biggest possible output of one call, counted in output frames
        val needed = (frames * growth * 1.25).toInt() + 7200
        if (buffer.size < needed) buffer = ByteArray(needed)
        val n = Lame.encode(handle, samples, offset, frames, buffer)
        if (n < 0) throw IOException("The MP3 encoder failed ($n)")
        raf.write(buffer, 0, n)
    }

    override fun finish() {
        if (buffer.size < 7200) buffer = ByteArray(7200)
        val n = Lame.flush(handle, buffer)
        if (n < 0) throw IOException("The MP3 encoder failed ($n)")
        raf.write(buffer, 0, n)
        // the first frame was left empty on purpose: now it can be filled with the real length
        val tag = ByteArray(8192)
        val size = Lame.tag(handle, tag)
        if (size > 0) {
            raf.seek(0)
            raf.write(tag, 0, size)
        }
        close()
    }

    override fun abort() {
        close()
        file.delete()
    }

    private fun close() {
        if (closed) return
        closed = true
        Lame.close(handle)
        raf.close()
    }
}
