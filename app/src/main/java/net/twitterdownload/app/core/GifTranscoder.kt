package net.twitterdownload.app.core

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File
import java.io.FileOutputStream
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
        /** WebView（Chromium）抽帧需要；为 null 时跳过该路径 */
        context: Context? = null,
        maxWidth: Int = 480,
        fps: Int = 12,
        maxFrames: Int = 200,
        isCancelled: () -> Boolean = { false },
        /** 回调实际使用的解码引擎，便于在记录里显示与排查 */
        onEngine: (String) -> Unit = {},
        /** 回调失败原因（首选项失败时），用于记录诊断 */
        onNote: (String) -> Unit = {},
    ): Long {
        val temp = File.createTempFile("gif_enc_", ".gif", video.parentFile)
        var source: File? = null
        try {
            // 0) WebView（Chromium 内核）抽帧：
            //    系统解不了的容器、jcodec 偏色的视频，走这条路最可靠
            var ok = false
            if (context != null) {
                ok = runCatching {
                    FileOutputStream(temp).use { stream ->
                        WebViewGifSource.transcode(
                            context = context,
                            video = video,
                            output = stream,
                            maxWidth = maxWidth,
                            fps = fps,
                            maxFrames = maxFrames,
                            isCancelled = isCancelled,
                        )
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    val reason = "${it.javaClass.simpleName}: ${it.message}"
                    onNote("webview 失败 $reason")
                    android.util.Log.w("GifTranscode", "webview failed: $reason")
                }.isSuccess
                if (ok) onEngine("webview")
                if (!ok && temp.exists()) temp.delete()
            }

            // 1) 系统 MediaMetadataRetriever（WebView 不可用时的后备）
            if (!ok) {
                // X 的媒体常带 iso5/iso6 brand，系统解析器兼容性差，先归一化成 isom
                source = normalizeMp4Brand(video)
                ok = runCatching {
                    FileOutputStream(temp).use { stream ->
                        transcodeByRetriever(source!!, stream, maxWidth, fps, maxFrames, isCancelled)
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    val reason = "${it.javaClass.simpleName}: ${it.message}"
                    onNote("retriever 失败 $reason")
                    android.util.Log.w("GifTranscode", "retriever failed: $reason")
                }.isSuccess
                if (ok) onEngine("retriever")
                if (!ok && temp.exists()) temp.delete()
            }

            // 2) MediaCodec 解码
            if (!ok) {
                ok = runCatching {
                    FileOutputStream(temp).use { stream ->
                        CodecGifTranscoder.transcode(
                            video = source!!,
                            output = stream,
                            maxWidth = maxWidth,
                            fps = fps,
                            maxFrames = maxFrames,
                            isCancelled = isCancelled,
                        )
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    val reason = "${it.javaClass.simpleName}: ${it.message}"
                    onNote("codec 失败 $reason")
                    android.util.Log.w("GifTranscode", "codec failed: $reason")
                }.isSuccess
                if (ok) onEngine("codec")
                if (!ok && temp.exists()) temp.delete()
            }

            // 3) jcodec 兜底：纯 Java，可解系统解不了的容器，
            //    但对部分视频（如 480x510、SPS 带裁剪）解码会偏色，只作最后手段
            if (!ok) {
                ok = runCatching {
                    FileOutputStream(temp).use { stream ->
                        JcodecGifSource.transcode(
                            video = video,
                            output = stream,
                            maxWidth = maxWidth,
                            fps = fps,
                            maxFrames = maxFrames,
                            isCancelled = isCancelled,
                        )
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    val reason = "${it.javaClass.simpleName}: ${it.message}"
                    onNote("jcodec 失败 $reason")
                    android.util.Log.w("GifTranscode", "jcodec failed: $reason")
                }.isSuccess
                if (ok) onEngine("jcodec")
            }

            if (!ok) throw IllegalStateException("GIF 转码失败")
            if (!temp.exists() || temp.length() <= 0) throw IllegalStateException("GIF 编码结果为空")
            temp.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            return temp.length()
        } finally {
            if (temp.exists()) temp.delete()
            if (source != null && source != video) source.delete()
        }
    }

    /**
     * 把 MP4 的 ftyp brand 从 iso5/iso6 改成 isom，提升系统解析器兼容性。
     * 只处理 20MB 以内的小文件（GIF 源通常几十 KB ~ 几 MB）。
     */
    private fun normalizeMp4Brand(file: File): File {
        if (!file.exists() || file.length() > 20L * 1024 * 1024) return file
        return try {
            val head = ByteArray(32)
            java.io.FileInputStream(file).use { it.read(head) }
            if (head.size < 32) return file
            if (String(head, 4, 4, Charsets.US_ASCII) != "ftyp") return file

            val brand = String(head, 8, 4, Charsets.US_ASCII)
            if (brand == "isom" || brand == "mp41" || brand == "mp42" || brand == "avc1") return file

            val bytes = ByteArray(file.length().toInt())
            java.io.FileInputStream(file).use { stream ->
                var offset = 0
                while (offset < bytes.size) {
                    val read = stream.read(bytes, offset, bytes.size - offset)
                    if (read <= 0) break
                    offset += read
                }
            }
            "isom".toByteArray(Charsets.US_ASCII).copyInto(bytes, 8)
            "isom".toByteArray(Charsets.US_ASCII).copyInto(bytes, 16)

            val fixed = File(file.parentFile, "${file.nameWithoutExtension}_isom.mp4")
            java.io.FileOutputStream(fixed).use { it.write(bytes) }
            android.util.Log.i("GifTranscode", "brand $brand -> isom, size=${bytes.size}")
            fixed
        } catch (e: Exception) {
            android.util.Log.w("GifTranscode", "brand normalize failed: ${e.message}")
            file
        }
    }

    private fun transcodeByRetriever(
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
                val probe = frameAt(retriever, 0, 12, 320, 320)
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

        // fMP4（iso5/iso6）对精确帧索引支持较差，按「精确 → 同步帧 → 前一个同步帧」逐级降级
        val options = intArrayOf(
            MediaMetadataRetriever.OPTION_CLOSEST,
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            for (option in options) {
                val scaled = runCatching {
                    retriever.getScaledFrameAtTime(timeUs, option, width, height)
                }.getOrNull()
                if (scaled != null) return scaled
            }
        }

        for (option in options) {
            val raw = runCatching { retriever.getFrameAtTime(timeUs, option) }.getOrNull()
                ?: continue
            return runCatching {
                val scaled = Bitmap.createScaledBitmap(raw, width, height, true)
                if (scaled !== raw) raw.recycle()
                scaled
            }.getOrDefault(raw)
        }
        return null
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
