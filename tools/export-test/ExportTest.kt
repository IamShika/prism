// Offline checks for the export code. Runs on a normal computer, no phone needed.
// This program makes the files; verify.py decodes them with ffmpeg and compares. See tools/export-test/run.sh
import com.prism.musicplayer.export.ExportFormat
import com.prism.musicplayer.export.ExportPlan
import com.prism.musicplayer.export.FrameTrimmer
import com.prism.musicplayer.export.createEncoder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

var failures = 0

fun check(name: String, ok: Boolean, detail: String = "") {
    println((if (ok) "PASS  " else "FAIL  ") + name + (if (detail.isNotEmpty()) "  [$detail]" else ""))
    if (!ok) failures++
}

/** Interleaved 16-bit stereo: two different tones plus a little noise, with a noisy burst in the middle. */
fun music(frames: Int, rate: Int, seed: Int = 1): ShortArray {
    val rnd = Random(seed)
    val out = ShortArray(frames * 2)
    for (i in 0 until frames) {
        val t = i.toDouble() / rate
        val burst = if (i in frames * 2 / 5 until frames * 3 / 5) 0.4 else 0.01
        val l = 0.35 * sin(2 * PI * 220 * t) + 0.2 * sin(2 * PI * 1760 * t * (1 + 0.1 * sin(t))) + burst * (rnd.nextDouble() - 0.5)
        val r = 0.3 * sin(2 * PI * 330 * t) + 0.2 * sin(2 * PI * 1320 * t) + burst * (rnd.nextDouble() - 0.5)
        out[i * 2] = (l * 32767).toInt().toShort()
        out[i * 2 + 1] = (r * 32767).toInt().toShort()
    }
    return out
}

fun toFloats(s: ShortArray) = FloatArray(s.size) { s[it] / 32768f }

val chunkSizes = intArrayOf(1000, 777, 4096, 1, 5000, 333)

/** Feeds [samples] to the encoder in pieces of odd sizes, so block boundaries are not lucky. */
fun encode(format: ExportFormat, file: File, rate: Int, samples: FloatArray) {
    val enc = createEncoder(format, file, rate)
    val frames = samples.size / 2
    var done = 0
    var k = 0
    while (done < frames) {
        val n = minOf(chunkSizes[k++ % chunkSizes.size], frames - done)
        enc.write(samples, done, n)
        done += n
    }
    enc.finish()
}

fun rawInts(values: IntArray, bytes: Int): ByteArray {
    val b = ByteBuffer.allocate(values.size * bytes).order(ByteOrder.LITTLE_ENDIAN)
    for (v in values) if (bytes == 2) b.putShort(v.toShort()) else b.putInt(v)
    return b.array()
}

fun main(args: Array<String>) {
    println("Export tests\n")
    val dir = File(args[0]).also { it.mkdirs() }
    val manifest = StringBuilder()

    // name, file, format, rate, frames, expected file, expected kind (s16 / s24 / f32 / -)
    fun add(name: String, format: ExportFormat, rate: Int, floats: FloatArray, expected: ByteArray?, kind: String) {
        val file = File(dir, "$name.${format.extension}")
        encode(format, file, rate, floats)
        var exp = "-"
        if (expected != null) {
            exp = File(dir, "$name.expected").also { it.writeBytes(expected) }.name
        }
        manifest.append("$name\t${file.name}\t${format.name}\t$rate\t${floats.size / 2}\t$exp\t$kind\n")
    }

    val songRate = 44100
    val m16 = music(songRate * 6, songRate)
    val f16 = toFloats(m16)
    val e16 = rawInts(IntArray(m16.size) { m16[it].toInt() }, 2)

    // true 24-bit sound (the low 8 bits are not zero) and the same sound as floats
    val rnd = Random(5)
    val i24 = IntArray(m16.size) { (m16[it] * 256 + rnd.nextInt(-128, 128)).coerceIn(-8388608, 8388607) }
    val f24 = FloatArray(i24.size) { i24[it] / 8388608f }
    val e24 = rawInts(i24, 4)
    val e32 = ByteBuffer.allocate(f24.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { b -> f24.forEach { b.putFloat(it) } }.array()

    add("music_wav16", ExportFormat.WAV_16, songRate, f16, e16, "s16")
    add("music_wav24", ExportFormat.WAV_24, songRate, f24, e24, "s24")
    add("music_wav32f", ExportFormat.WAV_32F, songRate, f24, e32, "f32")
    add("music_flac16", ExportFormat.FLAC_16, songRate, f16, e16, "s16")
    add("music_flac24", ExportFormat.FLAC_24, songRate, f24, e24, "s24")
    // 16-bit sound saved as 24-bit: the empty low bits must cost nothing
    add("music16in24_flac24", ExportFormat.FLAC_24, songRate, f16, rawInts(IntArray(m16.size) { m16[it] * 256 }, 4), "s24")
    add("music16in24_wav24", ExportFormat.WAV_24, songRate, f16, rawInts(IntArray(m16.size) { m16[it] * 256 }, 4), "s24")

    // other sample rates
    for (rate in intArrayOf(48000, 22050, 96000, 8000)) {
        val s = music(rate * 2, rate, rate)
        add("rate${rate}_flac16", ExportFormat.FLAC_16, rate, toFloats(s), rawInts(IntArray(s.size) { s[it].toInt() }, 2), "s16")
        add("rate${rate}_wav16", ExportFormat.WAV_16, rate, toFloats(s), rawInts(IntArray(s.size) { s[it].toInt() }, 2), "s16")
    }

    // lengths around the 4096-frame block size, including tiny ones
    for (frames in intArrayOf(1, 2, 5, 100, 4095, 4096, 4097, 8192, 8192 + 17)) {
        val s = music(frames, songRate, frames)
        val e = rawInts(IntArray(s.size) { s[it].toInt() }, 2)
        add("len${frames}_flac16", ExportFormat.FLAC_16, songRate, toFloats(s), e, "s16")
        add("len${frames}_wav16", ExportFormat.WAV_16, songRate, toFloats(s), e, "s16")
    }

    // silence, one side silent, identical channels, full-scale noise, full-scale square (clipping), out-of-range input
    val silence = ShortArray(songRate * 2)
    add("silence_flac16", ExportFormat.FLAC_16, songRate, toFloats(silence), rawInts(IntArray(silence.size), 2), "s16")
    add("silence_flac24", ExportFormat.FLAC_24, songRate, toFloats(silence), rawInts(IntArray(silence.size), 4), "s24")
    val oneSide = ShortArray(m16.size) { if (it % 2 == 0) m16[it] else 0 }
    add("oneside_flac16", ExportFormat.FLAC_16, songRate, toFloats(oneSide), rawInts(IntArray(oneSide.size) { oneSide[it].toInt() }, 2), "s16")
    val mono = ShortArray(m16.size) { m16[it - it % 2] }
    add("mono_flac16", ExportFormat.FLAC_16, songRate, toFloats(mono), rawInts(IntArray(mono.size) { mono[it].toInt() }, 2), "s16")
    val r2 = Random(9)
    val noise = ShortArray(songRate * 2) { r2.nextInt(-32768, 32768).toShort() }
    add("noise_flac16", ExportFormat.FLAC_16, songRate, toFloats(noise), rawInts(IntArray(noise.size) { noise[it].toInt() }, 2), "s16")
    val noise24 = IntArray(songRate * 2) { r2.nextInt(-8388608, 8388608) }
    add("noise_flac24", ExportFormat.FLAC_24, songRate, FloatArray(noise24.size) { noise24[it] / 8388608f }, rawInts(noise24, 4), "s24")
    val square = ShortArray(songRate) { if ((it / 2 / 50) % 2 == 0) 32767 else -32768 }
    add("square_flac16", ExportFormat.FLAC_16, songRate, toFloats(square), rawInts(IntArray(square.size) { square[it].toInt() }, 2), "s16")
    val loud = FloatArray(6000) { if (it % 3 == 0) 3f else if (it % 3 == 1) -3f else 0.5f }
    val loudExp = rawInts(IntArray(loud.size) { Math.round(loud[it] * 32768f).coerceIn(-32768, 32767) }, 2)
    add("clip_wav16", ExportFormat.WAV_16, songRate, loud, loudExp, "s16")
    add("clip_flac16", ExportFormat.FLAC_16, songRate, loud, loudExp, "s16")

    // MP3: same rate (compared with the source), and rates the encoder has to convert
    for (rate in intArrayOf(44100, 48000, 32000)) {
        val s = music(rate * 6, rate, rate)
        val floats = toFloats(s)
        val exp = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { b -> floats.forEach { b.putFloat(it) } }.array()
        add("mp3_$rate", ExportFormat.MP3_320, rate, floats, exp, "f32")
    }
    for (rate in intArrayOf(22050, 96000, 8000, 88200)) {
        add("mp3_$rate", ExportFormat.MP3_320, rate, toFloats(music(rate * 3, rate, rate)), null, "-")
    }
    add("mp3_short", ExportFormat.MP3_320, 44100, toFloats(music(500, 44100)), null, "-")
    add("mp3_silence", ExportFormat.MP3_320, 44100, FloatArray(44100 * 2 * 2), null, "-")

    File(dir, "manifest.tsv").writeText(manifest.toString())

    // ---- abort leaves nothing behind
    for (format in listOf(ExportFormat.WAV_16, ExportFormat.FLAC_16, ExportFormat.MP3_320)) {
        val f = File(dir, "aborted.${format.extension}")
        val enc = createEncoder(format, f, 44100)
        enc.write(f16, 0, 5000)
        enc.abort()
        check("Abort deletes the half-written ${format.extension} file", !f.exists())
    }

    // ---- trimming
    run {
        val t = FrameTrimmer(1500, 4200)
        val kept = ArrayList<Pair<Int, Int>>()
        var chunkStart = 0
        for (size in intArrayOf(1000, 1000, 1000, 1000, 1000, 1000)) {
            val (offset, count) = t.next(size)
            if (count > 0) kept.add(Pair(chunkStart + offset, chunkStart + offset + count))
            chunkStart += size
            if (t.done) break
        }
        check("Trimmer keeps frames 1500 to 4200 exactly",
            kept == listOf(Pair(1500, 2000), Pair(2000, 3000), Pair(3000, 4000), Pair(4000, 4200)), kept.toString())
        check("Trimmer says when it is done", t.done)
        val whole = FrameTrimmer(0)
        check("Trimmer with no markers keeps everything", whole.next(777) == Pair(0, 777) && !whole.done)
        val past = FrameTrimmer(5000, 6000)
        check("Trimmer skips whole pieces before the start", past.next(1000) == Pair(0, 0) && !past.done)
        check("Trimmer starts in the middle of a piece", FrameTrimmer(300).next(1000) == Pair(300, 700))
        val skipped = FrameTrimmer(5000, 6000, firstFrame = 4500)
        check("Trimmer knows the decoder skipped ahead", skipped.next(1000) == Pair(500, 500) && skipped.next(1000) == Pair(0, 500) && skipped.done)
        check("Trimmer with end before start keeps nothing", FrameTrimmer(100, 100).next(50).second == 0)
    }
    check("Size guesses", ExportPlan.estimateBytes(ExportFormat.WAV_32F, 1000, 44100) == 8000L && ExportPlan.estimateBytes(ExportFormat.MP3_320, 44100, 44100) == 40000L)
    check("Marker range in frames", ExportPlan.frameRange(1500, 90000, 44100) == Pair(66150L, 3969000L))
    check("End marker 0 means to the end", ExportPlan.frameRange(0, 0, 48000) == Pair(0L, Long.MAX_VALUE))
    check("MP3 output rates", listOf(8000, 22050, 32000, 44100, 48000, 88200, 96000, 176400, 192000).map { ExportPlan.mp3OutRate(it) }
        == listOf(44100, 44100, 32000, 44100, 48000, 44100, 48000, 44100, 48000))
    check("File name: trimmed", ExportPlan.fileName("Hello: World?", ExportFormat.FLAC_24, true) == "Hello World (trimmed).flac")
    check("File name: whole song", ExportPlan.fileName("Song", ExportFormat.MP3_320, false) == "Song.mp3")
    check("File name: nothing usable", ExportPlan.fileName("///", ExportFormat.WAV_16, false) == "Song.wav")

    println()
    if (failures != 0) { println("$failures TEST(S) FAILED so far"); System.exit(1) }
    println("(kotlin part ok; now decoding the files)")
}
