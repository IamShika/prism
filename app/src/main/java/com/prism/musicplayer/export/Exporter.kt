package com.prism.musicplayer.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.prism.musicplayer.data.AlbumNaming
import com.prism.musicplayer.data.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** What to tell the user when an export is over. */
class ExportResult(val ok: Boolean, val message: String)

/**
 * Turns a song into a file in another format, optionally only the part between the start and end markers.
 * The new file is saved in the phone's Music folder, in "Prism Exports". The original is never touched.
 */
object Exporter {

    private const val FOLDER = "Prism Exports"

    /** Everything the decoder's callback needs to remember between pieces. */
    private class Work {
        var encoder: AudioEncoder? = null
        var trimmer: FrameTrimmer? = null
        var written = 0L
        var error: Exception? = null // the decoder would swallow errors thrown inside its callback, so they are kept here
    }

    /**
     * Exports [song] as [format]. [startMs] and [endMs] are the markers (0 = from the start / to the end).
     * [onProgress] goes from 0 to 1. Cancelling the coroutine stops it and leaves nothing behind.
     */
    suspend fun export(
        context: Context,
        song: Song,
        format: ExportFormat,
        startMs: Long,
        endMs: Long,
        onProgress: (Float) -> Unit,
    ): ExportResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val job = coroutineContext[Job]
        val name = ExportPlan.fileName(song.title, format, trimmed = startMs > 0L || endMs > 0L)
        val folder = File(app.cacheDir, "export").also { it.mkdirs() }
        folder.listFiles()?.forEach { it.delete() } // leftovers of an export that was cut short
        val temp = File(folder, "export.tmp")
        val work = Work()
        try {
            val rate = ExportDecoder.decode(app, song.uri, startMs, endMs, song.durationMs, onProgress, { job?.isActive == false }) { sampleRate, position, samples, frames ->
                try {
                    var trimmer = work.trimmer
                    if (trimmer == null) {
                        val (from, to) = ExportPlan.frameRange(startMs, endMs, sampleRate)
                        checkSpace(app, ExportPlan.estimateBytes(format, minOf(to, song.durationMs * sampleRate / 1000) - from, sampleRate))
                        trimmer = FrameTrimmer(from, to, position)
                        work.trimmer = trimmer
                        work.encoder = createEncoder(format, temp, sampleRate)
                    }
                    val (offset, count) = trimmer.next(frames)
                    if (count > 0) {
                        work.encoder!!.write(samples, offset, count)
                        work.written += count
                    }
                    !trimmer.done
                } catch (e: Exception) {
                    work.error = e
                    false // stop decoding
                }
            }
            work.error?.let { throw it }
            if (job?.isActive == false) throw CancellationException("Export cancelled")

            val encoder = work.encoder
            if (rate == 0 || encoder == null) return@withContext ExportResult(false, "This song couldn't be read, so nothing was exported.")
            if (work.written == 0L) return@withContext ExportResult(false, "Nothing was exported: the markers leave no sound.")
            encoder.finish()
            work.encoder = null

            val where = save(app, temp, name, format.mime)
            ExportResult(true, "Saved $name in $where")
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) { // the MP3 library is missing for this phone's processor
            ExportResult(false, "${format.label} isn't available on this phone. Try FLAC or WAV.")
        } catch (e: IOException) {
            ExportResult(false, "The file couldn't be read or saved: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: Exception) {
            ExportResult(false, "Export failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            work.encoder?.abort()
            temp.delete()
        }
    }

    /** The finished file is first built in the app's cache and then copied, so the phone needs room for it twice. */
    private fun checkSpace(context: Context, bytes: Long) {
        val free = context.cacheDir.usableSpace
        if (free < bytes * 2 + (50L shl 20)) {
            throw IOException("Not enough free space: about ${bytes * 2 shr 20} MB needed, ${free shr 20} MB free")
        }
    }

    /** Puts the finished file in Music/Prism Exports and tells Android about it. Returns the folder for the message. */
    @Suppress("DEPRECATION")
    private fun save(context: Context, source: File, name: String, mime: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, AlbumNaming.relativePath(FOLDER))
                put(MediaStore.Audio.Media.IS_PENDING, 1) // hidden from other apps until it is complete
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore refused the new file")
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Could not open the new file")
                out.use { stream -> source.inputStream().use { it.copyTo(stream, 1 shl 16) } }
                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null) // no half-file left behind
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create the folder")
            val target = File(dir, AlbumNaming.uniqueName(name, dir.list()?.toList().orEmpty()))
            try {
                source.copyTo(target)
            } catch (e: Exception) {
                target.delete()
                throw e
            }
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
        }
        return AlbumNaming.relativePath(FOLDER)
    }
}
