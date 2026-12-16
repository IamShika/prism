package com.prism.musicplayer.export

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Writes a lossless stereo FLAC file (16 or 24-bit) without any library.
 *
 * Every block of 4096 frames picks the best of left/right, left/side, side/right and mid/side, then each
 * channel uses the best of five simple predictors (fixed order 0 to 4) with Rice coding. That is the
 * "fast" end of what the FLAC reference encoder does: files come out a few percent bigger than
 * `flac -8`, but they are valid, lossless and decode everywhere. Silence is stored as a constant and
 * unused low bits ("wasted bits", e.g. 16-bit sound saved as 24-bit) cost nothing.
 *
 * Input values are the float multiplied by 32768 (16-bit) or 8388608 (24-bit) and rounded.
 */
class FlacEncoder(private val file: File, private val sampleRate: Int, private val bps: Int) : AudioEncoder {

    init {
        require(bps == 16 || bps == 24) { "FLAC bit depth must be 16 or 24" }
    }

    private val raf = RandomAccessFile(file, "rw").also {
        it.setLength(0)
        it.write(streamInfoBlock(0, 0, ByteArray(16))) // placeholder, filled in by finish()
    }
    private val md5 = MessageDigest.getInstance("MD5")
    private val left = IntArray(BLOCK)
    private val right = IntArray(BLOCK)
    private val mid = IntArray(BLOCK)
    private val side = IntArray(BLOCK)
    private val shifted = IntArray(BLOCK)
    private val residual = IntArray(BLOCK)
    private val partSums = LongArray(1 shl MAX_PARTITION_ORDER)
    private val md5Bytes = ByteArray(BLOCK * 2 * (bps / 8))
    private val frame = BitWriter()
    private var filled = 0
    private var totalFrames = 0L
    private var frameNumber = 0L
    private var minFrameBytes = Int.MAX_VALUE
    private var maxFrameBytes = 0
    private var blocks = 0
    private var lastBlockSize = 0

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        val scale = if (bps == 16) 32768f else 8388608f
        val low = -(1 shl (bps - 1))
        val high = (1 shl (bps - 1)) - 1
        for (f in offset until offset + frames) {
            left[filled] = Math.round(samples[f * 2] * scale).coerceIn(low, high)
            right[filled] = Math.round(samples[f * 2 + 1] * scale).coerceIn(low, high)
            if (++filled == BLOCK) {
                encodeBlock(BLOCK)
                filled = 0
            }
        }
    }

    override fun finish() {
        if (filled > 0) encodeBlock(filled)
        raf.seek(0)
        raf.write(streamInfoBlock(totalFrames, if (totalFrames == 0L) 0 else minFrameBytes, md5.digest()))
        raf.close()
    }

    override fun abort() {
        try {
            raf.close()
        } finally {
            file.delete()
        }
    }

    // ---------------------------------------------------------------- the file's start

    /** "fLaC" plus the one metadata block every FLAC file needs (STREAMINFO, 34 bytes). */
    private fun streamInfoBlock(total: Long, minFrame: Int, md5: ByteArray): ByteArray {
        val w = BitWriter()
        w.put(0x664C6143L, 32) // "fLaC"
        w.put(1, 1) // this is the last metadata block
        w.put(0, 7) // type 0: STREAMINFO
        w.put(34, 24)
        // every block is 4096 frames except the last, which may be shorter; a one-block file says so
        // (the format does not allow a size below 16 in this field, even for a tiny file)
        val only = if (blocks == 1) maxOf(16, lastBlockSize).toLong() else BLOCK.toLong()
        w.put(only, 16)
        w.put(only, 16)
        w.put(if (total == 0L) 0 else minFrame.toLong(), 24)
        w.put(maxFrameBytes.toLong(), 24)
        w.put(sampleRate.toLong(), 20)
        w.put(1, 3) // two channels
        w.put((bps - 1).toLong(), 5)
        w.put(total, 36)
        for (b in md5) w.put(b.toLong() and 0xFF, 8)
        return w.bytes()
    }

    // ---------------------------------------------------------------- one block

    private fun encodeBlock(n: Int) {
        // what the decoder will check the finished file against
        var o = 0
        val bytes = bps / 8
        for (i in 0 until n) {
            val l = left[i]
            val r = right[i]
            for (b in 0 until bytes) md5Bytes[o++] = (l shr (8 * b)).toByte()
            for (b in 0 until bytes) md5Bytes[o++] = (r shr (8 * b)).toByte()
        }
        md5.update(md5Bytes, 0, o)

        for (i in 0 until n) {
            side[i] = left[i] - right[i]
            mid[i] = (left[i] + right[i]) shr 1
        }
        // pick the stereo mode whose two channels look cheapest
        val costL = estimate(left, n, bps)
        val costR = estimate(right, n, bps)
        val costM = estimate(mid, n, bps)
        val costS = estimate(side, n, bps + 1)
        var mode = 1 // channel assignment code: 1 = left and right as they are
        var best = costL + costR
        if (costL + costS < best) { mode = 8; best = costL + costS }
        if (costS + costR < best) { mode = 9; best = costS + costR }
        if (costM + costS < best) { mode = 10 }

        frame.reset()
        writeFrameHeader(n, mode)
        when (mode) {
            1 -> { subframe(left, n, bps); subframe(right, n, bps) }
            8 -> { subframe(left, n, bps); subframe(side, n, bps + 1) }
            9 -> { subframe(side, n, bps + 1); subframe(right, n, bps) }
            else -> { subframe(mid, n, bps); subframe(side, n, bps + 1) }
        }
        frame.alignToByte()
        frame.put(Crc.crc16(frame.raw(), frame.size()).toLong(), 16)

        raf.write(frame.raw(), 0, frame.size())
        minFrameBytes = minOf(minFrameBytes, frame.size())
        maxFrameBytes = maxOf(maxFrameBytes, frame.size())
        blocks++
        lastBlockSize = n
        totalFrames += n
        frameNumber++
    }

    private fun writeFrameHeader(n: Int, mode: Int) {
        frame.put(0x3FFE, 14) // sync
        frame.put(0, 1) // reserved
        frame.put(0, 1) // block size is fixed
        frame.put(if (n == BLOCK) 12 else if (n <= 256) 6 else 7, 4)
        frame.put(0, 4) // sample rate: see STREAMINFO
        frame.put(mode.toLong(), 4)
        frame.put(if (bps == 16) 4 else 6, 3)
        frame.put(0, 1)
        frame.utf8(frameNumber)
        if (n != BLOCK) frame.put((n - 1).toLong(), if (n <= 256) 8 else 16)
        frame.put(Crc.crc8(frame.raw(), frame.size()).toLong(), 8)
    }

    // ---------------------------------------------------------------- one channel of a block

    /** About how many bits one channel will take: Rice coding after the best predictor, or the samples as they are if that is less. */
    private fun estimate(x: IntArray, n: Int, depth: Int): Double {
        val sums = predictorSums(x, n)
        val order = bestOrder(sums, n)
        val rice = n * (Math.log(1.0 + sums[order].toDouble() / n) / Math.log(2.0) + 2.5)
        return minOf(rice, n.toDouble() * depth)
    }

    /** For orders 0 to 4: the total size of the prediction errors over the samples every order can predict. */
    private fun predictorSums(x: IntArray, n: Int): LongArray {
        val sums = LongArray(5)
        for (i in 4 until n) {
            val e0 = x[i].toLong()
            val e1 = e0 - x[i - 1]
            val e2 = e1 - (x[i - 1].toLong() - x[i - 2])
            val e3 = e2 - (x[i - 1].toLong() - 2L * x[i - 2] + x[i - 3])
            val e4 = e3 - (x[i - 1].toLong() - 3L * x[i - 2] + 3L * x[i - 3] - x[i - 4])
            sums[0] += Math.abs(e0)
            sums[1] += Math.abs(e1)
            sums[2] += Math.abs(e2)
            sums[3] += Math.abs(e3)
            sums[4] += Math.abs(e4)
        }
        return sums
    }

    private fun bestOrder(sums: LongArray, n: Int): Int {
        var best = 0
        for (k in 1..4) if (k < n && sums[k] < sums[best]) best = k
        return best
    }

    /** Writes one channel [x] of [n] samples that are [depth] bits wide. */
    private fun subframe(x: IntArray, n: Int, depth: Int) {
        var any = 0
        var same = true
        for (i in 0 until n) {
            any = any or x[i]
            if (x[i] != x[0]) same = false
        }
        if (same) { // constant (includes silence)
            frame.put(0, 8) // pad bit, type CONSTANT, no wasted bits
            frame.put(x[0].toLong() and mask(depth), depth)
            return
        }
        val wasted = Integer.numberOfTrailingZeros(any) // any != 0: the samples are not all equal
        val d = depth - wasted
        for (i in 0 until n) shifted[i] = x[i] shr wasted

        val order = bestOrder(predictorSums(shifted, n), n)
        for (i in order until n) residual[i] = predict(shifted, i, order)
        var pOrder = 0
        for (p in 0..MAX_PARTITION_ORDER) {
            if (n and ((1 shl p) - 1) == 0 && (n shr p) > order) pOrder = p else break
        }
        pOrder = chooseBestPartitionOrder(n, order, pOrder)

        // cost check against storing the samples as they are (only likely for noise)
        val partCost = partitionBits(n, order, pOrder)
        val verbatimBits = n.toLong() * d
        val useVerbatim = order * d.toLong() + partCost >= verbatimBits

        frame.put(0, 1)
        frame.put(if (useVerbatim) 1 else (8 + order).toLong(), 6)
        if (wasted > 0) {
            frame.put(1, 1)
            frame.unary(wasted - 1L)
        } else {
            frame.put(0, 1)
        }
        if (useVerbatim) {
            for (i in 0 until n) frame.put(shifted[i].toLong() and mask(d), d)
            return
        }
        for (i in 0 until order) frame.put(shifted[i].toLong() and mask(d), d)
        writeResidual(n, order, pOrder)
    }

    private fun predict(s: IntArray, i: Int, order: Int): Int {
        val a = s[i].toLong()
        val p = when (order) {
            0 -> 0L
            1 -> s[i - 1].toLong()
            2 -> 2L * s[i - 1] - s[i - 2]
            3 -> 3L * s[i - 1] - 3L * s[i - 2] + s[i - 3]
            else -> 4L * s[i - 1] - 6L * s[i - 2] + 4L * s[i - 3] - s[i - 4]
        }
        return (a - p).toInt()
    }

    // ---------------------------------------------------------------- Rice coding

    private fun zigzag(v: Int): Long = ((v shl 1) xor (v shr 31)).toLong() and 0xFFFFFFFFL

    /** Fills [partSums] with the totals for 2^[pOrder] partitions. */
    private fun sumPartitions(n: Int, order: Int, pOrder: Int) {
        val size = n shr pOrder
        for (j in 0 until (1 shl pOrder)) {
            var s = 0L
            val from = if (j == 0) order else j * size
            for (i in from until (j + 1) * size) s += zigzag(residual[i])
            partSums[j] = s
        }
    }

    private fun riceParam(sum: Long, count: Int): Int {
        if (count <= 0 || sum <= count) return 0
        return (63 - java.lang.Long.numberOfLeadingZeros(sum / count)).coerceIn(0, 30)
    }

    private fun estimatedBits(sum: Long, count: Int): Long {
        val k = riceParam(sum, count)
        return 5L + count.toLong() * (k + 1) + (sum shr k)
    }

    private fun partitionBits(n: Int, order: Int, pOrder: Int): Long {
        sumPartitions(n, order, pOrder)
        val size = n shr pOrder
        var bits = 6L // coding method and partition order
        for (j in 0 until (1 shl pOrder)) bits += estimatedBits(partSums[j], if (j == 0) size - order else size)
        return bits
    }

    /** Tries every allowed partition order up to [maxOrder] and returns the cheapest. */
    private fun chooseBestPartitionOrder(n: Int, order: Int, maxOrder: Int): Int {
        var best = 0
        var bestBits = Long.MAX_VALUE
        for (p in 0..maxOrder) {
            val bits = partitionBits(n, order, p)
            if (bits < bestBits) { bestBits = bits; best = p }
        }
        return best
    }

    private fun writeResidual(n: Int, order: Int, pOrder: Int) {
        val size = n shr pOrder
        frame.put(1, 2) // Rice coding with 5-bit parameters
        frame.put(pOrder.toLong(), 4)
        for (j in 0 until (1 shl pOrder)) {
            val from = if (j == 0) order else j * size
            val to = (j + 1) * size
            // the cheapest parameter is next to the one the average suggests
            var sum = 0L
            for (i in from until to) sum += zigzag(residual[i])
            val guess = riceParam(sum, to - from)
            var bestK = guess
            var bestBits = Long.MAX_VALUE
            for (k in maxOf(0, guess - 1)..minOf(30, guess + 1)) {
                var bits = 0L
                for (i in from until to) bits += (zigzag(residual[i]) shr k) + 1 + k
                if (bits < bestBits) { bestBits = bits; bestK = k }
            }
            frame.put(bestK.toLong(), 5)
            for (i in from until to) {
                val u = zigzag(residual[i])
                frame.unary(u shr bestK)
                if (bestK > 0) frame.put(u and mask(bestK), bestK)
            }
        }
    }

    private fun mask(bits: Int): Long = (1L shl bits) - 1

    // ---------------------------------------------------------------- bits and checksums

    /** Collects bits, most significant first. */
    private class BitWriter {
        private var buf = ByteArray(1 shl 16)
        private var len = 0
        private var acc = 0L
        private var nacc = 0

        fun reset() { len = 0; acc = 0; nacc = 0 }
        fun size(): Int = len
        fun raw(): ByteArray = buf
        fun bytes(): ByteArray = buf.copyOf(len)

        /** Writes the lowest [bits] bits (at most 32) of [value]. */
        fun put(value: Long, bits: Int) {
            if (bits == 0) return
            acc = (acc shl bits) or (value and ((1L shl bits) - 1))
            nacc += bits
            while (nacc >= 8) {
                nacc -= 8
                if (len == buf.size) buf = buf.copyOf(buf.size * 2)
                buf[len++] = (acc ushr nacc).toByte()
            }
            acc = acc and ((1L shl nacc) - 1)
        }

        /** [zeros] zero bits, then a one. */
        fun unary(zeros: Long) {
            var left = zeros
            while (left >= 32) { put(0, 32); left -= 32 }
            put(1, left.toInt() + 1)
        }

        fun alignToByte() { if (nacc > 0) put(0, 8 - nacc) }

        /** A number the way UTF-8 writes characters (FLAC uses it for the frame number). */
        fun utf8(v: Long) {
            if (v < 0x80) { put(v, 8); return }
            var extra = 1
            while (extra < 6 && v >= (1L shl (5 * extra + 6))) extra++
            put(((0xFF00 shr (extra + 1)) and 0xFF).toLong() or (v shr (6 * extra)), 8)
            for (i in extra - 1 downTo 0) put(0x80L or ((v shr (6 * i)) and 0x3F), 8)
        }
    }

    private object Crc {
        private val t8 = IntArray(256) { i ->
            var c = i
            repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x07 else c shl 1 }
            c and 0xFF
        }
        private val t16 = IntArray(256) { i ->
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x8005 else c shl 1 }
            c and 0xFFFF
        }

        fun crc8(data: ByteArray, len: Int): Int {
            var c = 0
            for (i in 0 until len) c = t8[c xor (data[i].toInt() and 0xFF)]
            return c
        }

        fun crc16(data: ByteArray, len: Int): Int {
            var c = 0
            for (i in 0 until len) c = ((c shl 8) and 0xFFFF) xor t16[(c shr 8) xor (data[i].toInt() and 0xFF)]
            return c
        }
    }

    private companion object {
        const val BLOCK = 4096
        const val MAX_PARTITION_ORDER = 8
    }
}
