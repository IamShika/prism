package com.prism.musicplayer.export

import com.prism.musicplayer.data.AlbumNaming
import java.io.File

/** The file types a song can be exported as. */
enum class ExportFormat(val label: String, val note: String, val extension: String, val mime: String) {
    WAV_16("WAV 16-bit", "Uncompressed, CD quality", "wav", "audio/x-wav"),
    WAV_24("WAV 24-bit", "Uncompressed, extra headroom for editing", "wav", "audio/x-wav"),
    WAV_32F("WAV 32-bit float", "Uncompressed, studio format", "wav", "audio/x-wav"),
    FLAC_16("FLAC 16-bit", "Lossless, roughly half the size of WAV", "flac", "audio/flac"),
    FLAC_24("FLAC 24-bit", "Lossless, 24-bit", "flac", "audio/flac"),
    MP3_320("MP3 320 kbps", "Best MP3 quality, plays everywhere", "mp3", "audio/mpeg"),
}

/**
 * Takes sound as interleaved stereo floats (-1..1), left, right, left, right... and writes a file.
 * No Android code in the implementations except [Mp3Encoder]'s native library, so the rest
 * can be tested on a normal computer (tools/export-test/run.sh).
 */
interface AudioEncoder {
    /** Encodes [frames] stereo frames, starting at frame [offset] of [samples]. */
    fun write(samples: FloatArray, offset: Int, frames: Int)

    /** Finishes the file. */
    fun finish()

    /** Gives up: closes and deletes the half-written file. */
    fun abort()
}

/** Makes the encoder for [format], writing to [file]. */
fun createEncoder(format: ExportFormat, file: File, sampleRate: Int): AudioEncoder = when (format) {
    ExportFormat.WAV_16, ExportFormat.WAV_24, ExportFormat.WAV_32F -> WavEncoder(file, sampleRate, format)
    ExportFormat.FLAC_16 -> FlacEncoder(file, sampleRate, 16)
    ExportFormat.FLAC_24 -> FlacEncoder(file, sampleRate, 24)
    ExportFormat.MP3_320 -> Mp3Encoder(file, sampleRate, 320)
}

/** Keeps only the frames from [startFrame] up to (not including) [endFrame] of a stream that arrives in pieces. */
class FrameTrimmer(private val startFrame: Long, private val endFrame: Long = Long.MAX_VALUE, firstFrame: Long = 0L) {
    private var position = firstFrame // the song's frame number of the first piece (not 0 when the decoder skipped ahead)

    /** True once everything wanted has been seen, so the decoder can stop. */
    val done: Boolean get() = position >= endFrame

    /** For the next piece of [frames] frames: which part to keep, as (offset, count). Count may be 0. */
    fun next(frames: Int): Pair<Int, Int> {
        val from = maxOf(position, startFrame)
        val to = minOf(position + frames, endFrame)
        val slice = if (to > from) Pair((from - position).toInt(), (to - from).toInt()) else Pair(0, 0)
        position += frames
        return slice
    }
}

object ExportPlan {

    /** About how many bytes the finished file takes, with a safe (large) guess for FLAC. */
    fun estimateBytes(format: ExportFormat, frames: Long, sampleRate: Int): Long = when (format) {
        ExportFormat.WAV_16 -> frames * 4
        ExportFormat.WAV_24 -> frames * 6
        ExportFormat.WAV_32F -> frames * 8
        ExportFormat.FLAC_16 -> frames * 4
        ExportFormat.FLAC_24 -> frames * 6
        ExportFormat.MP3_320 -> frames * 40_000 / sampleRate
    }

    /** The first frame to keep and the frame to stop at (exclusive) for markers in milliseconds. An end of 0 means "to the end". */
    fun frameRange(startMs: Long, endMs: Long, sampleRate: Int): Pair<Long, Long> {
        val start = startMs.coerceAtLeast(0L) * sampleRate / 1000
        val end = if (endMs > 0L) endMs * sampleRate / 1000 else Long.MAX_VALUE
        return Pair(start, end)
    }

    /**
     * MP3 at 320 kbps only exists for 32, 44.1 and 48 kHz. Other rates are converted by the encoder:
     * high rates down to 48 or 44.1 kHz, low rates up to 44.1 kHz.
     */
    fun mp3OutRate(inRate: Int): Int = when {
        inRate == 32000 || inRate == 44100 || inRate == 48000 -> inRate
        inRate > 48000 -> if (inRate % 44100 == 0) 44100 else 48000
        else -> 44100
    }

    /** "Song Title (trimmed).flac". Characters Android doesn't allow in file names are removed. */
    fun fileName(title: String, format: ExportFormat, trimmed: Boolean): String {
        val stem = AlbumNaming.sanitize(title) ?: "Song"
        return stem + (if (trimmed) " (trimmed)" else "") + "." + format.extension
    }
}
