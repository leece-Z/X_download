package net.twitterdownload.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException

/**
 * 自研 MP4 样本解析 + MediaCodec 解码。
 *
 * 用途：X 的部分媒体使用 iso5/iso6 brand 的标准 MP4，Android MediaExtractor 会直接
 * 判为"没有视频轨道"（日志：找不到可解码的视频轨道）。这里自己解析 stbl 拿到样本表，
 * 把 AVC 数据直接喂给系统解码器。
 */
object Mp4SampleSource {

    private const val MAX_FILE_BYTES = 32L * 1024 * 1024
    private const val TAG = "Mp4Samples"

    class Sample(val offset: Int, val size: Int, val timeUs: Long, val sync: Boolean)

    class Track(
        val width: Int,
        val height: Int,
        val csd0: ByteArray,
        val csd1: ByteArray,
        val samples: List<Sample>,
        val durationUs: Long,
    )

    fun read(file: File): Track? {
        if (!file.exists() || file.length() <= 0 || file.length() > MAX_FILE_BYTES) return null
        return try {
            val data = file.readBytes()
            val moov = findBox(data, 0, data.size, "moov") ?: return null
            val trak = findVideoTrak(data, moov.first, moov.second) ?: return null
            val mdia = findBox(data, trak.first, trak.second, "mdia") ?: return null
            val minf = findBox(data, mdia.first, mdia.second, "minf") ?: return null
            val stbl = findBox(data, minf.first, minf.second, "stbl") ?: return null

            val stsd = findBox(data, stbl.first, stbl.second, "stsd") ?: return null
            val entry = parseVisualEntry(data, stsd.first, stsd.second) ?: return null

            val stsz = parseSizes(data, findBox(data, stbl.first, stbl.second, "stsz")) ?: return null
            val chunkOffsets = parseChunkOffsets(
                data,
                findBox(data, stbl.first, stbl.second, "stco")
                    ?: findBox(data, stbl.first, stbl.second, "co64"),
            ) ?: return null
            val stsc = parseSampleToChunk(data, findBox(data, stbl.first, stbl.second, "stsc"))
                ?: return null
            val deltas = parseTimeToSample(data, findBox(data, stbl.first, stbl.second, "stts"))
                ?: return null
            val syncSamples = parseSyncSamples(data, findBox(data, stbl.first, stbl.second, "stss"))

            val samples = ArrayList<Sample>(stsz.size)
            var sampleIndex = 0
            var timeUs = 0L
            var chunk = 1
            while (chunk <= chunkOffsets.size && sampleIndex < stsz.size) {
                val perChunk = samplesPerChunk(stsc, chunk)
                var offset = chunkOffsets[chunk - 1]
                for (i in 0 until perChunk) {
                    if (sampleIndex >= stsz.size) break
                    val size = stsz[sampleIndex]
                    val sync = syncSamples == null || syncSamples.contains(sampleIndex + 1)
                    samples += Sample(offset.toInt(), size, timeUs, sync)
                    offset += size
                    timeUs += deltas.getOrElse(sampleIndex) { 33_333L }
                    sampleIndex++
                }
                chunk++
            }
            if (samples.isEmpty()) return null

            Track(
                width = entry.width,
                height = entry.height,
                csd0 = entry.sps,
                csd1 = entry.pps,
                samples = samples,
                durationUs = timeUs,
            )
        } catch (e: Exception) {
            android.util.Log.w(TAG, "parse failed: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    /** 逐样本喂码，回调返回 false 提前结束。 */
    fun decode(
        file: File,
        track: Track,
        onFrame: (Bitmap, Long) -> Boolean,
        isCancelled: () -> Boolean,
    ) {
        val data = file.readBytes()
        val format = MediaFormat.createVideoFormat("video/avc", track.width, track.height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(track.csd0))
            setByteBuffer("csd-1", ByteBuffer.wrap(track.csd1))
        }

        val codec = MediaCodec.createDecoderByType("video/avc")
        try {
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var outputDone = false
            var index = 0
            var eosQueued = false
            var lastOutputAt = System.currentTimeMillis()
            var colorFormat = 0
            var stride = track.width
            var sliceHeight = track.height

            while (!outputDone) {
                if (isCancelled()) throw CancellationException("已取消")
                if (System.currentTimeMillis() - lastOutputAt > 12_000) {
                    throw IllegalStateException("解码超时")
                }

                if (!eosQueued) {
                    if (index < track.samples.size) {
                        val inIndex = codec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val sample = track.samples[index]
                            val buffer = codec.getInputBuffer(inIndex)
                            if (buffer != null && sample.size in 1..(data.size - sample.offset)) {
                                buffer.clear()
                                buffer.put(data, sample.offset, sample.size)
                                codec.queueInputBuffer(inIndex, 0, sample.size, sample.timeUs, 0)
                            } else {
                                codec.queueInputBuffer(inIndex, 0, 0, sample.timeUs, 0)
                            }
                            index++
                        }
                    } else {
                        val inIndex = codec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            // EOS 只能发一次，否则解码器会提前终止并丢弃后续输出
                            codec.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            eosQueued = true
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val formatOut = codec.outputFormat
                    colorFormat = runCatching {
                        formatOut.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                    }.getOrDefault(0)
                    stride = runCatching { formatOut.getInteger("stride") }
                        .getOrDefault(track.width)
                    sliceHeight = runCatching { formatOut.getInteger("slice-height") }
                        .getOrDefault(track.height)
                    android.util.Log.i(
                        TAG,
                        "output color=$colorFormat stride=$stride slice=$sliceHeight",
                    )
                }
                if (outIndex >= 0) {
                    lastOutputAt = System.currentTimeMillis()
                    if (info.size > 0) {
                        val image = codec.getOutputImage(outIndex)
                        val bitmap = if (image != null) {
                            runCatching { toBitmap(image) }.getOrNull()
                        } else {
                            val buffer = codec.getOutputBuffer(outIndex)
                            if (buffer != null) {
                                runCatching {
                                    buffer.position(info.offset)
                                    buffer.limit(info.offset + info.size)
                                    // slice() 后索引从 0 开始，避免 offset 偏移导致读错区域
                                    bufferToBitmap(
                                        buffer.slice(), track.width, track.height,
                                        stride, sliceHeight, colorFormat,
                                    )
                                }.onFailure {
                                    android.util.Log.w(TAG, "yuv convert failed: ${it.message}")
                                }.getOrNull()
                            } else {
                                null
                            }
                        }
                        if (bitmap != null) {
                            val keep = onFrame(bitmap, info.presentationTimeUs)
                            bitmap.recycle()
                            if (!keep) outputDone = true
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    // ------------------------------------------------------------------ 解析

    private class Entry(val width: Int, val height: Int, val sps: ByteArray, val pps: ByteArray)

    private fun u32(d: ByteArray, p: Int): Long =
        ((d[p].toLong() and 0xFF) shl 24) or ((d[p + 1].toLong() and 0xFF) shl 16) or
            ((d[p + 2].toLong() and 0xFF) shl 8) or (d[p + 3].toLong() and 0xFF)

    private fun u16(d: ByteArray, p: Int): Int =
        ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)

    private fun tag(d: ByteArray, p: Int): String = String(d, p, 4, Charsets.US_ASCII)

    private fun findBox(d: ByteArray, start: Int, end: Int, type: String): Pair<Int, Int>? {
        var p = start
        while (p + 8 <= end) {
            var size = u32(d, p).toInt()
            val t = tag(d, p + 4)
            var header = 8
            if (size == 1) {
                if (p + 16 > end) return null
                size = u32(d, p + 8).toInt()
                header = 16
            } else if (size == 0) {
                size = end - p
            }
            if (size < header || p + size > end) return null
            if (t == type) return Pair(p + header, p + size)
            p += size
        }
        return null
    }

    private fun findVideoTrak(d: ByteArray, start: Int, end: Int): Pair<Int, Int>? {
        var p = start
        while (p + 8 <= end) {
            val size = u32(d, p).toInt()
            val t = tag(d, p + 4)
            if (size < 8 || p + size > end) return null
            if (t == "trak") {
                val body = Pair(p + 8, p + size)
                val mdia = findBox(d, body.first, body.second, "mdia")
                if (mdia != null) {
                    val hdlr = findBox(d, mdia.first, mdia.second, "hdlr")
                    if (hdlr != null && hdlr.first + 12 <= hdlr.second) {
                        // hdlr: version/flags(4) pre_defined(4) handler_type(4)
                        val handler = tag(d, hdlr.first + 8)
                        if (handler == "vide") return body
                    }
                }
            }
            p += size
        }
        return null
    }

    private fun parseVisualEntry(d: ByteArray, start: Int, end: Int): Entry? {
        if (start + 8 > end) return null
        var p = start + 4 // skip version/flags
        if (p + 4 > end) return null
        p += 4 // entry_count
        if (p + 8 > end) return null
        val entrySize = u32(d, p).toInt()
        val entryType = tag(d, p + 4)
        if (entrySize < 86 || p + entrySize > end) return null
        if (entryType != "avc1" && entryType != "avc3") return null

        val width = u16(d, p + 8 + 24)
        val height = u16(d, p + 8 + 26)

        val childStart = p + 86
        val childEnd = p + entrySize
        val avcC = findBox(d, childStart, childEnd, "avcC") ?: return null
        val c = avcC.first
        if (c + 8 > avcC.second) return null

        var q = c + 5
        val numSps = d[q].toInt() and 0x1F
        q++
        if (q + 2 > avcC.second) return null
        val spsLen = u16(d, q)
        q += 2
        if (q + spsLen > avcC.second) return null
        val sps = d.copyOfRange(q, q + spsLen)
        q += spsLen
        if (q + 1 > avcC.second) return null
        val numPps = d[q].toInt() and 0xFF
        q++
        if (numPps < 1 || q + 2 > avcC.second) return null
        val ppsLen = u16(d, q)
        q += 2
        if (q + ppsLen > avcC.second) return null
        val pps = d.copyOfRange(q, q + ppsLen)

        if (numSps < 1 || spsLen <= 0 || ppsLen <= 0) return null
        return Entry(width, height, withStartCode(sps), withStartCode(pps))
    }

    private fun withStartCode(nal: ByteArray): ByteArray {
        val out = ByteArray(nal.size + 4)
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1
        nal.copyInto(out, 4)
        return out
    }

    private fun parseSizes(d: ByteArray, box: Pair<Int, Int>?): IntArray? {
        if (box == null) return null
        val p = box.first
        if (p + 12 > box.second) return null
        val fixed = u32(d, p + 4).toInt()
        val count = u32(d, p + 8).toInt()
        if (count <= 0 || count > 200_000) return null
        val sizes = IntArray(count)
        if (fixed > 0) {
            sizes.fill(fixed)
            return sizes
        }
        var q = p + 12
        for (i in 0 until count) {
            if (q + 4 > box.second) return null
            sizes[i] = u32(d, q).toInt()
            q += 4
        }
        return sizes
    }

    private fun parseChunkOffsets(d: ByteArray, box: Pair<Int, Int>?): LongArray? {
        if (box == null) return null
        val p = box.first
        if (p + 8 > box.second) return null
        val is64 = tag(d, p - 4) == "co64"
        val count = u32(d, p + 4).toInt()
        if (count <= 0 || count > 200_000) return null
        val step = if (is64) 8 else 4
        var q = p + 8
        if (q + count * step > box.second) return null
        val offsets = LongArray(count)
        for (i in 0 until count) {
            offsets[i] = if (is64) u32(d, q) shl 32 or u32(d, q + 4) else u32(d, q)
            q += step
        }
        return offsets
    }

    private fun parseSampleToChunk(d: ByteArray, box: Pair<Int, Int>?): List<IntArray>? {
        if (box == null) return null
        val p = box.first
        if (p + 8 > box.second) return null
        val count = u32(d, p + 4).toInt()
        if (count <= 0 || count > 200_000) return null
        var q = p + 8
        val entries = ArrayList<IntArray>(count)
        for (i in 0 until count) {
            if (q + 12 > box.second) return null
            entries += intArrayOf(
                u32(d, q).toInt(),
                u32(d, q + 4).toInt(),
                u32(d, q + 8).toInt(),
            )
            q += 12
        }
        return entries
    }

    private fun samplesPerChunk(entries: List<IntArray>, chunk: Int): Int {
        var result = entries.firstOrNull()?.get(1) ?: 1
        for (entry in entries) {
            if (chunk >= entry[0]) result = entry[1] else break
        }
        return result.coerceAtLeast(1)
    }

    private fun parseTimeToSample(d: ByteArray, box: Pair<Int, Int>?): LongArray? {
        if (box == null) return null
        val p = box.first
        if (p + 8 > box.second) return null
        val entryCount = u32(d, p + 4).toInt()
        if (entryCount <= 0 || entryCount > 200_000) return null
        var q = p + 8
        val deltas = ArrayList<Long>(1024)
        for (i in 0 until entryCount) {
            if (q + 8 > box.second) break
            val count = u32(d, q).toInt()
            val delta = u32(d, q + 4)
            q += 8
            for (j in 0 until count.coerceAtMost(200_000)) deltas += delta
            if (deltas.size > 200_000) break
        }
        return deltas.toLongArray()
    }

    private fun parseSyncSamples(d: ByteArray, box: Pair<Int, Int>?): Set<Int>? {
        if (box == null) return null
        val p = box.first
        if (p + 8 > box.second) return null
        val count = u32(d, p + 4).toInt()
        if (count <= 0 || count > 200_000) return null
        var q = p + 8
        val set = HashSet<Int>(count)
        for (i in 0 until count) {
            if (q + 4 > box.second) break
            set += u32(d, q).toInt()
            q += 4
        }
        return set
    }

    // ------------------------------------------------------------------ 解码

    /** 软件解码器常输出 YUV420Planar/SemiPlanar，此时只能用 ByteBuffer 手动转换。 */
    private fun bufferToBitmap(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        colorFormat: Int,
    ): Bitmap? {
        val w = width
        val h = height
        if (w <= 0 || h <= 0 || w % 2 != 0 || h % 2 != 0) return null

        val yStride = if (stride >= w) stride else w
        val ySlice = if (sliceHeight >= h) sliceHeight else h
        val ySize = yStride * ySlice
        val chromaHeight = ySlice / 2

        val expected = w * h * 3 / 2
        android.util.Log.i(
            TAG,
            "yuv limit=${buffer.limit()} expected=$expected color=$colorFormat stride=$yStride",
        )

        val nv21 = ByteArray(w * h + 2 * (w / 2) * (h / 2))

        var out = 0
        for (row in 0 until h) {
            val base = row * yStride
            if (base + w > buffer.limit()) return null
            buffer.position(base)
            buffer.get(nv21, out, w)
            out += w
        }

        out = w * h
        when (colorFormat) {
            // COLOR_FormatYUV420Planar：Y + U + V 三块平面
            19 -> {
                val uBase = ySize
                val vBase = ySize + yStride / 2 * chromaHeight
                for (row in 0 until h / 2) {
                    for (col in 0 until w / 2) {
                        val ui = uBase + row * (yStride / 2) + col
                        val vi = vBase + row * (yStride / 2) + col
                        if (vi >= buffer.limit()) return null
                        nv21[out++] = buffer.get(vi)
                        nv21[out++] = buffer.get(ui)
                    }
                }
            }
            // COLOR_FormatYUV420SemiPlanar / PackedSemiPlanar：UV 交错
            21, 39 -> {
                val uvBase = ySize
                for (row in 0 until h / 2) {
                    for (col in 0 until w / 2) {
                        val base = uvBase + row * yStride + col * 2
                        if (base + 1 >= buffer.limit()) return null
                        val u = buffer.get(base)
                        val v = buffer.get(base + 1)
                        nv21[out++] = v
                        nv21[out++] = u
                    }
                }
            }
            else -> return null
        }

        val yuv = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        val jpeg = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, w, h), 85, jpeg)
        val bytes = jpeg.toByteArray()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun toBitmap(image: Image): Bitmap {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val ySize = width * height
        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val nv21 = ByteArray(ySize + 2 * chromaWidth * chromaHeight)

        val yBuffer = yPlane.buffer
        var position = 0
        for (row in 0 until height) {
            yBuffer.position(row * yPlane.rowStride)
            yBuffer.get(nv21, position, width)
            position += width
        }

        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val rowStride = uPlane.rowStride
        val pixelStride = uPlane.pixelStride
        position = ySize
        for (row in 0 until chromaHeight) {
            var offset = row * rowStride
            for (col in 0 until chromaWidth) {
                nv21[position++] = vBuffer.get(offset)
                nv21[position++] = uBuffer.get(offset)
                offset += pixelStride
            }
        }

        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val jpeg = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, width, height), 85, jpeg)
        val bytes = jpeg.toByteArray()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("YUV 转 Bitmap 失败")
    }
}
