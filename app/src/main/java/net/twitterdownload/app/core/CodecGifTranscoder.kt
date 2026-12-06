package net.twitterdownload.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CancellationException

/**
 * MediaCodec 版 GIF 转码：用于 MediaMetadataRetriever 解不动的容器（如 X 的 fMP4 / iso5+iso6）。
 *
 * 流程：MediaExtractor 读轨 → MediaCodec 解码 → Image(YUV_420_888) → NV21 → JPEG → Bitmap
 * 两遍解码：第一遍采样调色板，第二遍按目标帧率编码。
 */
object CodecGifTranscoder {

    private const val TAG = "GifCodec"
    private const val MAX_SAMPLES = 30_000
    private const val SAMPLE_FRAME_STEP = 20

    private class TrackInfo(
        val path: String,
        val trackIndex: Int,
        val format: MediaFormat,
        val mime: String,
        val width: Int,
        val height: Int,
        val durationUs: Long,
    )

    fun transcode(
        video: File,
        output: OutputStream,
        maxWidth: Int = 480,
        fps: Int = 12,
        maxFrames: Int = 200,
        isCancelled: () -> Boolean = { false },
    ): Long {
        // 优先自研解析（绕过 MediaExtractor 对 iso5/iso6 容器的兼容问题）
        val mp4Track = Mp4SampleSource.read(video)
        if (mp4Track != null) {
            val first = mp4Track.samples.firstOrNull()
            android.util.Log.i(
                TAG,
                "sample decode: ${mp4Track.width}x${mp4Track.height} samples=${mp4Track.samples.size} " +
                    "csd0=${mp4Track.csd0.size} csd1=${mp4Track.csd1.size} " +
                    "s0=${first?.offset}/${first?.size} file=${video.length()}",
            )
            return transcodeBySamples(video, mp4Track, output, maxWidth, fps, maxFrames, isCancelled)
        }

        val info = probe(video) ?: throw IllegalStateException("找不到可解码的视频轨道")

        val scale = minOf(1f, maxWidth.toFloat() / info.width)
        val outW = (info.width * scale).toInt().coerceIn(2, 2048)
        val outH = (info.height * scale).toInt().coerceIn(2, 2048)

        val frameCount = if (info.durationUs > 0) {
            ((info.durationUs / 1_000_000.0) * fps).toInt().coerceIn(1, maxFrames)
        } else {
            maxFrames.coerceAtMost(60)
        }

        // 第一遍：采样调色板
        val samples = IntArray(MAX_SAMPLES)
        var sampleCount = 0
        var visited = 0
        decode(info) { bmp, _ ->
            if (isCancelled()) throw CancellationException("已取消")
            if (visited % SAMPLE_FRAME_STEP == 0) {
                val scaled = scale(bmp, outW, outH)
                sampleCount = collectSamples(scaled, samples, sampleCount)
                scaled.recycle()
            }
            visited++
            sampleCount < MAX_SAMPLES
        }
        if (sampleCount <= 0) throw IllegalStateException("解码后没有可用画面")

        val palette = GifPalette.build(samples, sampleCount, 256)
        val lut = GifPalette.buildLut(palette, 256)

        // 第二遍：按时间抽帧编码
        val counter = CountingOutputStream(output)
        val encoder = GifEncoder(counter, outW, outH)
        encoder.setPalette(palette, 256)
        encoder.writeHeader()

        val delayCs = (100 / fps).coerceAtLeast(2)
        val stepUs = 1_000_000L / fps
        var nextTargetUs = 0L
        var emitted = 0
        val indices = ByteArray(outW * outH)

        decode(info) { bmp, presentationTimeUs ->
            if (isCancelled()) throw CancellationException("已取消")
            if (presentationTimeUs + stepUs / 2 < nextTargetUs) return@decode true
            if (emitted >= frameCount) return@decode false

            val scaled = scale(bmp, outW, outH)
            mapToIndices(scaled, lut, indices)
            scaled.recycle()
            encoder.addFrame(indices, delayCs)

            emitted++
            nextTargetUs += stepUs
            true
        }

        if (emitted == 0) throw IllegalStateException("未能解码出任何帧")
        encoder.finish()
        counter.flush()
        return counter.count
    }

    // ------------------------------------------------------------------ 内部

    /** 自研样本解析路径：两遍解码（采样调色板 → 按时间抽帧编码）。 */
    private fun transcodeBySamples(
        file: File,
        track: Mp4SampleSource.Track,
        output: OutputStream,
        maxWidth: Int,
        fps: Int,
        maxFrames: Int,
        isCancelled: () -> Boolean,
    ): Long {
        val srcWidth = track.width.coerceAtLeast(2)
        val srcHeight = track.height.coerceAtLeast(2)
        val scaleRatio = minOf(1f, maxWidth.toFloat() / srcWidth)
        val outW = (srcWidth * scaleRatio).toInt().coerceIn(2, 2048)
        val outH = (srcHeight * scaleRatio).toInt().coerceIn(2, 2048)

        val frameCount = if (track.durationUs > 0) {
            ((track.durationUs / 1_000_000.0) * fps).toInt().coerceIn(1, maxFrames)
        } else {
            maxFrames.coerceAtMost(60)
        }

        val samples = IntArray(MAX_SAMPLES)
        var sampleCount = 0
        var visited = 0
        Mp4SampleSource.decode(file, track, { bitmap, _ ->
            if (isCancelled()) throw CancellationException("已取消")
            if (visited % SAMPLE_FRAME_STEP == 0) {
                val small = scale(bitmap, outW, outH)
                sampleCount = collectSamples(small, samples, sampleCount)
                small.recycle()
            }
            visited++
            sampleCount < MAX_SAMPLES
        }, isCancelled)
        if (sampleCount <= 0) throw IllegalStateException("样本解码后没有可用画面")

        val palette = GifPalette.build(samples, sampleCount, 256)
        val lut = GifPalette.buildLut(palette, 256)

        val counter = CountingOutputStream(output)
        val encoder = GifEncoder(counter, outW, outH)
        encoder.setPalette(palette, 256)
        encoder.writeHeader()

        val delayCs = (100 / fps).coerceAtLeast(2)
        val stepUs = 1_000_000L / fps
        var nextTargetUs = 0L
        var emitted = 0
        val indices = ByteArray(outW * outH)

        Mp4SampleSource.decode(file, track, { bitmap, ptsUs ->
            if (isCancelled()) throw CancellationException("已取消")
            if (ptsUs + stepUs / 2 < nextTargetUs) return@decode true
            if (emitted >= frameCount) return@decode false

            val small = scale(bitmap, outW, outH)
            mapToIndices(small, lut, indices)
            small.recycle()
            encoder.addFrame(indices, delayCs)

            emitted++
            nextTargetUs += stepUs
            true
        }, isCancelled)

        if (emitted == 0) throw IllegalStateException("样本解码未产生帧")
        encoder.finish()
        counter.flush()
        return counter.count
    }

    private fun probe(video: File): TrackInfo? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(video.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (!mime.startsWith("video/")) continue
                val width = format.getInteger(MediaFormat.KEY_WIDTH)
                val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else {
                    0L
                }
                return TrackInfo(video.absolutePath, i, format, mime, width, height, duration)
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "probe failed: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            runCatching { extractor.release() }
        }
        return null
    }

    /** 解码一遍，回调返回 false 可提前结束。 */
    private fun decode(info: TrackInfo, onFrame: (Bitmap, Long) -> Boolean) {
        val extractor = MediaExtractor()
        val codec = MediaCodec.createDecoderByType(info.mime)
        try {
            extractor.setDataSource(info.path)
            extractor.selectTrack(info.trackIndex)
            codec.configure(info.format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastOutputAt = System.currentTimeMillis()

            while (!outputDone) {
                if (System.currentTimeMillis() - lastOutputAt > 12_000) {
                    throw IllegalStateException("解码超时（12s 无输出）")
                }
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)
                        val size = if (buffer != null) extractor.readSampleData(buffer, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIndex >= 0) {
                    lastOutputAt = System.currentTimeMillis()
                    if (bufferInfo.size > 0) {
                        val image = codec.getOutputImage(outIndex)
                        if (image != null) {
                            val bitmap = runCatching { imageToBitmap(image) }.getOrNull()
                            if (bitmap != null) {
                                val keep = onFrame(bitmap, bufferInfo.presentationTimeUs)
                                bitmap.recycle()
                                if (!keep) outputDone = true
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }
    }

    /** YUV_420_888 → Bitmap。
     *
     * 关键：必须以 plane.buffer 的初始 position 为基准（部分设备不是 0），
     * 且 U/V 各自有独立的 rowStride / pixelStride；否则整块色偏（青脸、色斑）。
     */
    private fun imageToBitmap(image: Image): Bitmap {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) throw IllegalStateException("YUV 尺寸无效")

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yBase = yBuffer.position()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()
        val yStride = yPlane.rowStride
        val uStride = uPlane.rowStride
        val vStride = vPlane.rowStride
        val uPixel = uPlane.pixelStride
        val vPixel = vPlane.pixelStride

        val chromaWidth = width / 2
        val chromaHeight = height / 2
        val nv21 = ByteArray(width * height + 2 * chromaWidth * chromaHeight)

        var out = 0
        for (row in 0 until height) {
            val rowBase = yBase + row * yStride
            for (col in 0 until width) {
                val index = rowBase + col
                nv21[out++] = if (index < yBuffer.limit()) yBuffer.get(index) else 0
            }
        }

        for (row in 0 until chromaHeight) {
            for (col in 0 until chromaWidth) {
                val vIdx = vBase + row * vStride + col * vPixel
                val uIdx = uBase + row * uStride + col * uPixel
                nv21[out++] = if (vIdx < vBuffer.limit()) vBuffer.get(vIdx) else 0
                nv21[out++] = if (uIdx < uBuffer.limit()) uBuffer.get(uIdx) else 0
            }
        }

        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val jpeg = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, width, height), 85, jpeg)
        val bytes = jpeg.toByteArray()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("YUV 转 Bitmap 失败")
    }

    private fun scale(source: Bitmap, width: Int, height: Int): Bitmap {
        if (source.width == width && source.height == height) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }
        return Bitmap.createScaledBitmap(source, width, height, true)
    }

    private fun collectSamples(bitmap: Bitmap, target: IntArray, start: Int): Int {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var count = start
        var i = 0
        while (i < pixels.size && count < target.size) {
            target[count++] = pixels[i] and 0xFFFFFF
            i += 16
        }
        return count
    }

    private fun mapToIndices(bitmap: Bitmap, lut: ByteArray, out: ByteArray) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = ((c shr 16) and 0xFF) shr 3
            val g = ((c shr 8) and 0xFF) shr 3
            val b = (c and 0xFF) shr 3
            out[i] = lut[(r shl 10) or (g shl 5) or b]
        }
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.flush()
        }
    }
}
