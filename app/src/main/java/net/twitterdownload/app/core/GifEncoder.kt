package net.twitterdownload.app.core

import java.io.OutputStream

/**
 * 极简 GIF89a 编码器（零依赖）：256 色全局调色板 + LZW + 无限循环。
 *
 * 只实现"全帧 + 不透明 + 全局调色板"这一条路径，够用且体积小。
 */
class GifEncoder(
    private val out: OutputStream,
    private val width: Int,
    private val height: Int,
) {

    private val palette = IntArray(256)

    fun setPalette(colors: IntArray, size: Int) {
        val n = size.coerceIn(2, 256)
        for (i in 0 until n) palette[i] = colors[i]
    }

    fun writeHeader() {
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        writeShort(width)
        writeShort(height)
        out.write(0xF7) // 有全局色表 · 8 位色分辨率 · 色表 256 项
        out.write(0)    // 背景色索引
        out.write(0)    // 像素宽高比

        for (i in 0 until 256) {
            val c = palette[i]
            out.write((c shr 16) and 0xFF)
            out.write((c shr 8) and 0xFF)
            out.write(c and 0xFF)
        }

        // NETSCAPE2.0：无限循环
        out.write(0x21)
        out.write(0xFF)
        out.write(0x0B)
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(0x03)
        out.write(0x01)
        writeShort(0)
        out.write(0)
    }

    fun addFrame(indices: ByteArray, delayCs: Int) {
        // 图形控制扩展：disposal = 1（保留上一帧），无透明
        out.write(0x21)
        out.write(0xF9)
        out.write(0x04)
        out.write(0x04)
        writeShort(delayCs)
        out.write(0)
        out.write(0)

        // 图像描述符：全屏、无局部色表、非交错
        out.write(0x2C)
        writeShort(0)
        writeShort(0)
        writeShort(width)
        writeShort(height)
        out.write(0)

        writeLzw(indices)
    }

    fun finish() {
        out.write(0x3B)
        out.flush()
    }

    // ------------------------------------------------------------------ 内部

    private fun writeShort(value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }

    /** GIF 变体 LZW：码长 9 起，最大 12，字典满则发 clear。 */
    private fun writeLzw(indices: ByteArray) {
        out.write(8) // LZW minimum code size

        val clearCode = 1 shl 8
        val endCode = clearCode + 1
        var codeSize = 9
        var nextCode = endCode + 1

        val dict = HashMap<Int, Int>(4096)
        val bytes = java.io.ByteArrayOutputStream(indices.size / 2 + 1024)

        var bitBuffer = 0
        var bitCount = 0

        fun emit(code: Int) {
            bitBuffer = bitBuffer or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                bytes.write(bitBuffer and 0xFF)
                bitBuffer = bitBuffer ushr 8
                bitCount -= 8
            }
        }

        emit(clearCode)

        var prefix = indices[0].toInt() and 0xFF
        for (i in 1 until indices.size) {
            val k = indices[i].toInt() and 0xFF
            val key = (prefix shl 8) or k
            val existing = dict[key]
            if (existing != null) {
                prefix = existing
                continue
            }

            emit(prefix)
            // 码长增长必须用「添加前」的 nextCode 判断（giflib 语义）：
            // 先写出当前码，再决定下一个码是否用更长的码长，否则编码器会比解码器早一位，整段错位。
            if (nextCode > (1 shl codeSize) - 1) {
                if (codeSize < 12) {
                    codeSize++
                } else {
                    emit(clearCode)
                    dict.clear()
                    codeSize = 9
                    nextCode = endCode + 1
                    prefix = k
                    continue
                }
            }
            dict[key] = nextCode
            nextCode++
            prefix = k
        }

        emit(prefix)
        emit(endCode)
        if (bitCount > 0) bytes.write(bitBuffer and 0xFF)

        val data = bytes.toByteArray()
        var offset = 0
        while (offset < data.size) {
            val len = minOf(255, data.size - offset)
            out.write(len)
            out.write(data, offset, len)
            offset += len
        }
        out.write(0)
    }
}

/** 中位切分量化 + 5-5-5 查找表。 */
object GifPalette {

    private const val LUT_SIZE = 32 * 32 * 32

    fun build(samples: IntArray, count: Int, maxColors: Int = 256): IntArray {
        if (count <= 0) return IntArray(maxColors) { 0 }

        val colors = IntArray(count) { samples[it] }
        val boxes = ArrayList<IntArray>()
        boxes.add(intArrayOf(0, count))

        while (boxes.size < maxColors) {
            var target = -1
            var bestRange = 0
            var bestChannel = 0

            for (i in boxes.indices) {
                val (start, end) = boxes[i]
                if (end - start < 2) continue
                var minR = 255; var maxR = 0
                var minG = 255; var maxG = 0
                var minB = 255; var maxB = 0
                for (j in start until end) {
                    val c = colors[j]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (r < minR) minR = r; if (r > maxR) maxR = r
                    if (g < minG) minG = g; if (g > maxG) maxG = g
                    if (b < minB) minB = b; if (b > maxB) maxB = b
                }
                val rRange = maxR - minR
                val gRange = maxG - minG
                val bRange = maxB - minB
                val range = maxOf(rRange, gRange, bRange)
                if (range > bestRange) {
                    bestRange = range
                    target = i
                    bestChannel = when (range) {
                        rRange -> 0
                        gRange -> 1
                        else -> 2
                    }
                }
            }

            if (target < 0 || bestRange == 0) break

            val (start, end) = boxes[target]
            val channel = bestChannel
            sortRange(colors, start, end, channel)
            val mid = (start + end) / 2
            boxes[target] = intArrayOf(start, mid)
            boxes.add(intArrayOf(mid, end))
        }

        val palette = IntArray(maxColors)
        for (i in boxes.indices) {
            val (start, end) = boxes[i]
            var r = 0L; var g = 0L; var b = 0L
            for (j in start until end) {
                val c = colors[j]
                r += (c shr 16) and 0xFF
                g += (c shr 8) and 0xFF
                b += c and 0xFF
            }
            val n = (end - start).coerceAtLeast(1)
            palette[i] = ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
        }
        for (i in boxes.size until maxColors) palette[i] = palette[boxes.size - 1]
        return palette
    }

    fun buildLut(palette: IntArray, size: Int): ByteArray {
        val lut = ByteArray(LUT_SIZE)
        val n = size.coerceIn(1, 256)
        for (r in 0..31) {
            val cr = (r shl 3) or (r shr 2)
            for (g in 0..31) {
                val cg = (g shl 3) or (g shr 2)
                for (b in 0..31) {
                    val cb = (b shl 3) or (b shr 2)
                    var best = 0
                    var bestDist = Int.MAX_VALUE
                    for (i in 0 until n) {
                        val p = palette[i]
                        val dr = ((p shr 16) and 0xFF) - cr
                        val dg = ((p shr 8) and 0xFF) - cg
                        val db = (p and 0xFF) - cb
                        val dist = dr * dr + dg * dg + db * db
                        if (dist < bestDist) {
                            bestDist = dist
                            best = i
                        }
                    }
                    lut[(r shl 10) or (g shl 5) or b] = best.toByte()
                }
            }
        }
        return lut
    }

    /** 按指定通道做计数排序（0~255 桶），避免装箱与 O(n log n)。 */
    private fun sortRange(colors: IntArray, start: Int, end: Int, channel: Int) {
        val shift = when (channel) {
            0 -> 16
            1 -> 8
            else -> 0
        }
        val buckets = Array(256) { ArrayList<Int>(4) }
        for (i in start until end) {
            val c = colors[i]
            buckets[(c shr shift) and 0xFF].add(c)
        }
        var index = start
        for (bucket in buckets) {
            for (c in bucket) colors[index++] = c
        }
    }
}
