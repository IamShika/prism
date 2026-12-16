package com.prism.musicplayer.export

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.prism.musicplayer.audio.PcmFormat

/**
 * Reads a song as stereo floats (-1..1) at the song's own sample rate, using the phone's own decoders.
 * Compressed songs: the decoder is asked for floating-point sound, or 16-bit if it can't do that.
 * WAV files: the sound is passed through as it is stored (16, 24, 32-bit or float), never relabelled.
 * Whatever comes out is converted by [PcmFormat.toFloats], which is exact for 16-bit.
 */
object ExportDecoder {

    /**
     * Decodes from about [startMs] (it jumps ahead instead of decoding everything before it).
     * Each piece is given to [sink] as (sample rate, the song's frame number of the piece's first frame, stereo floats, number of frames);
     * [sink] returns false when it has seen enough, which ends the decoding normally.
     * [endMs] (0 = whole song, use [songMs]) is only used to show progress (0..1 to [onProgress]).
     * Returns the sample rate, or 0 if there was no sound, [shouldStop] said stop, or the rate changed halfway.
     * Problems are thrown, so the caller can say what went wrong.
     */
    fun decode(
        context: Context,
        uri: Uri,
        startMs: Long,
        endMs: Long,
        songMs: Long,
        onProgress: (Float) -> Unit,
        shouldStop: () -> Boolean,
        sink: (Int, Long, FloatArray, Int) -> Boolean,
    ): Int {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)

            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    extractor.selectTrack(i)
                    format = candidate
                    break
                }
            }
            if (format == null) return 0
            val mime = format.getString(MediaFormat.KEY_MIME)!!

            // start a second early: the decoder needs a little run-up, and the trimmer throws that part away
            val seeked = startMs > 2000
            if (seeked) extractor.seekTo((startMs - 1000) * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val (decoder, configured) = openDecoder(mime, format)
            codec = decoder

            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var encoding = configured
            var emittedRate = 0 // the rate of the sound sent so far; it must never change

            var rawFloats = FloatArray(8192)
            var stereo = FloatArray(8192)
            val endFrames = (if (endMs in 1 until songMs) endMs else songMs) * rate / 1000
            var position = 0L // the song's frame number of the next frame
            var firstFrame = 0L

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (shouldStop()) return 0
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val out = decoder.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    val buffer = decoder.getOutputBuffer(out)
                    var wanted = true
                    if (buffer != null && info.size > 0 && channels > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        if (rawFloats.size < info.size / 2) rawFloats = FloatArray(info.size / 2)
                        val samples = PcmFormat.toFloats(buffer, encoding, rawFloats)
                        if (samples < 0) throw IllegalStateException("This song's sound format isn't supported (code $encoding)")
                        val frames = samples / channels
                        if (stereo.size < frames * 2) stereo = FloatArray(frames * 2)
                        PcmFormat.toStereoFloat(rawFloats, frames, channels, stereo)
                        if (frames > 0) {
                            if (emittedRate == 0) {
                                emittedRate = rate
                                if (seeked) position = info.presentationTimeUs * rate / 1_000_000
                                firstFrame = position
                            }
                            if (rate != emittedRate) return 0
                            wanted = sink(rate, position, stereo, frames)
                            position += frames
                        }
                    }
                    decoder.releaseOutputBuffer(out, false)
                    if (!wanted) return emittedRate
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // the decoder tells us what it really produces
                    val actual = decoder.outputFormat
                    if (actual.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (actual.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = actual.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    encoding = if (actual.containsKey(MediaFormat.KEY_PCM_ENCODING)) actual.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                }
                onProgress(((position - firstFrame).toFloat() / (endFrames - firstFrame).coerceAtLeast(1L)).coerceIn(0f, 1f))
            }
            return if (position > firstFrame) emittedRate else 0
        } finally {
            try {
                codec?.stop()
            } catch (e: Exception) {
                // already stopped
            }
            codec?.release()
            extractor.release()
        }
    }

    /**
     * A started decoder and the way its sound is stored. WAV ("audio/raw") is only passed through, so it is left as the file says;
     * telling it to give float sound would just relabel 16 or 24-bit numbers as float and turn the song into noise.
     * Other decoders are asked for float sound first, and for 16-bit if they refuse.
     */
    private fun openDecoder(mime: String, format: MediaFormat): Pair<MediaCodec, Int> {
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
            val stored = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            val decoder = MediaCodec.createDecoderByType(mime)
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
            } catch (e: Exception) {
                decoder.release()
                throw e
            }
            return Pair(decoder, stored)
        }
        for (encoding in intArrayOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)) {
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, encoding)
            val decoder = MediaCodec.createDecoderByType(mime)
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                return Pair(decoder, encoding)
            } catch (e: Exception) {
                decoder.release()
            }
        }
        throw IllegalStateException("No decoder could be started")
    }
}
