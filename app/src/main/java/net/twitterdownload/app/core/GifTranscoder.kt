package net.twitterdownload.app.core

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CancellationException

/**
 * 把视频（X 的 animated_gif 实际是无音轨 mp4）转成真正的 GIF。
 *
 * 做法：按固定帧率抽帧 → 中位切分取 256 色调色板 → LZW 编码。
 * 纯 SDK 实现，不依赖 FFmpeg 等第三方库。
 */
object GifTranscoder {

    private const val MAX_SAMPLES = 30_000
    private const val SAMPLE_STEP = 16

    fun transcode(
        video: File,
        output: OutputStream,
        maxWidth: Int = 480,
        fps: Int = 12,
        maxFrames: Int = 200,
        isCancelled: () -> Boolean = { false },
    ): Long {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(video.absolutePath)

            var width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            var height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L

            // 部分容器缺少宽高元数据，用首帧探测兜底
            if (width <= 0 || height <= 0) {
                val probe = runCatching {
                    retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST)
                }.getOrNull()
                if (probe != null) {
                    width = probe.width
                    height = probe.height
                    probe.recycle()
                }
            }
            if (width <= 0 || height <= 0) throw IllegalStateException("无法读取视频尺寸")

            val rotated = rotation == 90 || rotation == 270
            val visibleWidth = if (rotated) height else width
            val visibleHeight = if (rotated) width else height

            val scale = minOf(1f, maxWidth.toFloat() / visibleWidth)
            val targetW = (visibleWidth * scale).toInt().coerceAtLeast(2)
            val targetH = (visibleHeight * scale).toInt().coerceAtLeast(2)

            val frameCount = if (durationMs > 0) {
                ((durationMs / 1000.0) * fps).toInt().coerceIn(1, maxFrames)
            } else {
                1
            }

            val probe = frameAt(retriever, 0, fps, targetW, targetH)
                ?: throw IllegalStateException("视频首帧解码失败")
            val outW = probe.width
            val outH = probe.height

            // 1) 采样调色板：首帧 + 中间帧 + 末帧
            val samples = IntArray(MAX_SAMPLES)
            var sampleCount = 0
            val probeFrames = listOf(0, frameCount / 2, frameCount - 1).distinct()
            for ((index, idx) in probeFrames.withIndex()) {
                if (isCancelled()) throw CancellationException("已取消")
                val bmp = if (index == 0) probe else frameAt(retriever, idx, fps, outW, outH) ?: continue
                sampleCount = collectSamples(bmp, samples, sampleCount)
                if (index != 0) bmp.recycle()
                if (sampleCount >= MAX_SAMPLES) break
            }
            probe.recycle()
            if (sampleCount <= 0) throw IllegalStateException("视频没有可解析的画面")

            val palette = GifPalette.build(samples, sampleCount, 256)
            val lut = GifPalette.buildLut(palette, 256)

            // 2) 逐帧编码
            val counter = CountingOutputStream(output)
            val encoder = GifEncoder(counter, outW, outH)
            encoder.setPalette(palette, 256)
            encoder.writeHeader()

            val delayCs = (100 / fps).coerceAtLeast(2)
            val indices = ByteArray(outW * outH)

            for (i in 0 until frameCount) {
                if (isCancelled()) throw CancellationException("已取消")
                val bmp = frameAt(retriever, i, fps, outW, outH) ?: continue
                if (bmp.width != outW || bmp.height != outH) {
                    bmp.recycle()
                    continue
                }
                mapToIndices(bmp, lut, indices)
                bmp.recycle()
                encoder.addFrame(indices, delayCs)
            }

            encoder.finish()
            counter.flush()
            return counter.count
        } finally {
            runCatching { retriever.release() }
        }
    }

    // ------------------------------------------------------------------ 内部

    private fun frameAt(
        retriever: MediaMetadataRetriever,
        index: Int,
        fps: Int,
        width: Int,
        height: Int,
    ): Bitmap? {
        val timeUs = index.toLong() * 1_000_000L / fps

        // 先试系统缩放接口，不支持时退回原始帧 + 手动缩放
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val scaled = runCatching {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    width,
                    height,
                )
            }.getOrNull()
            if (scaled != null) return scaled
        }

        val raw = runCatching {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        }.getOrNull() ?: return null

        return runCatching {
            val scaled = Bitmap.createScaledBitmap(raw, width, height, true)
            if (scaled !== raw) raw.recycle()
            scaled
        }.getOrDefault(raw)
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
            i += SAMPLE_STEP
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
