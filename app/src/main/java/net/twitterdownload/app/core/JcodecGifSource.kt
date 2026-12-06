package net.twitterdownload.app.core

import android.graphics.Bitmap
import org.jcodec.api.specific.AVCMP4Adaptor
import org.jcodec.common.io.NIOUtils
import org.jcodec.common.model.ColorSpace
import org.jcodec.common.model.Picture
import org.jcodec.containers.mp4.demuxer.MP4Demuxer
import org.jcodec.scale.ColorUtil
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CancellationException

/**
 * 纯 Java（jcodec）H.264 解码 → GIF。
 *
 * 不依赖 Android 媒体框架，颜色处理与设备无关：
 *  - 解复用/取 SPS/PPS 交给 jcodec 的 AVCMP4Adaptor（内部处理 avcC）；
 *  - YUV→RGB 用 jcodec 的 ColorUtil，避免手工拼 NV21 造成的色偏；
 *  - 尺寸由首帧决定，不再依赖外部传入或自研 MP4 解析。
 */
object JcodecGifSource {

    private const val TAG = "JcodecGif"
    private const val MAX_SAMPLES = 24_000
    private const val SAMPLE_FRAME_STEP = 8

    fun transcode(
        video: File,
        output: OutputStream,
        maxWidth: Int = 480,
        fps: Int = 12,
        maxFrames: Int = 200,
        isCancelled: () -> Boolean = { false },
    ): Long {
        var srcW = 0
        var srcH = 0
        var outW = 0
        var outH = 0

        // 第一遍：首帧确定尺寸 + 采样调色板
        val samples = IntArray(MAX_SAMPLES)
        var sampleCount = 0
        var visited = 0
        decodeLoop(video, isCancelled) { picture, _ ->
            if (srcW == 0) {
                srcW = picture.width
                srcH = picture.height
                val ratio = minOf(1f, maxWidth.toFloat() / srcW.coerceAtLeast(1))
                outW = (srcW * ratio).toInt().coerceIn(2, 2048)
                outH = (srcH * ratio).toInt().coerceIn(2, 2048)
                android.util.Log.i(TAG, "decode ${srcW}x${srcH} -> ${outW}x${outH}")
            }
            if (visited % SAMPLE_FRAME_STEP == 0 && outW > 0) {
                val bitmap = pictureToBitmap(picture, outW, outH)
                if (bitmap != null) {
                    sampleCount = collectSamples(bitmap, samples, sampleCount)
                    bitmap.recycle()
                }
            }
            visited++
            sampleCount < MAX_SAMPLES && visited < 240
        }
        if (srcW <= 0 || outW <= 0) throw IllegalStateException("jcodec 未解出画面")
        if (sampleCount <= 0) throw IllegalStateException("jcodec 采样为空")

        val palette = GifPalette.build(samples, sampleCount, 256)
        val lut = GifPalette.buildLut(palette, 256)

        // 第二遍：按时间抽帧编码
        val counter = CountingOutputStream(output)
        val encoder = GifEncoder(counter, outW, outH)
        encoder.setPalette(palette, 256)
        encoder.writeHeader()

        val delayCs = (100 / fps).coerceAtLeast(2)
        val stepMs = 1000L / fps
        var nextTargetMs = 0L
        var emitted = 0
        val indices = ByteArray(outW * outH)

        decodeLoop(video, isCancelled) { picture, index ->
            val timeMs = index * stepMs
            when {
                emitted >= maxFrames -> false
                timeMs + stepMs / 2 < nextTargetMs -> true
                else -> {
                    val bitmap = pictureToBitmap(picture, outW, outH)
                    if (bitmap == null) {
                        true
                    } else {
                        mapToIndices(bitmap, lut, indices)
                        bitmap.recycle()
                        encoder.addFrame(indices, delayCs)
                        emitted++
                        nextTargetMs += stepMs
                        true
                    }
                }
            }
        }

        if (emitted == 0) throw IllegalStateException("jcodec 未产出任何帧")
        encoder.finish()
        counter.flush()
        android.util.Log.i(TAG, "encoded frames=$emitted bytes=${counter.count}")
        return counter.count
    }

    // ------------------------------------------------------------------ 内部

    /** 用 jcodec 官方 AVC 适配器解码，回调返回 false 提前结束。 */
    private fun decodeLoop(
        video: File,
        isCancelled: () -> Boolean,
        onFrame: (Picture, Int) -> Boolean,
    ) {
        val channel = NIOUtils.readableChannel(video)
        try {
            val demuxer = MP4Demuxer.createMP4Demuxer(channel)
            val tracks = demuxer.videoTracks
            if (tracks.isEmpty()) throw IllegalStateException("jcodec 未找到视频轨道")
            val track = tracks[0]

            val adaptor = AVCMP4Adaptor(track.meta)
            val buffers = adaptor.allocatePicture()

            var index = 0
            while (true) {
                if (isCancelled()) throw CancellationException("已取消")
                val packet = track.nextFrame() ?: break
                val picture = runCatching { adaptor.decodeFrame(packet, buffers) }
                    .onFailure {
                        android.util.Log.w(TAG, "decode frame failed: ${it.javaClass.simpleName} ${it.message}")
                    }
                    .getOrNull() ?: continue
                if (!onFrame(picture, index)) break
                index++
            }
        } finally {
            runCatching { channel.close() }
        }
    }

    /** jcodec Picture(YUV420) → Bitmap。
     *
     * 不要手工拼 NV21：jcodec 的色度平面填充与直觉不同，会导致整块偏色。
     * 用 jcodec 自带 Transform 转 RGB，其平面是 3 字节/像素（R,G,B）。
     */
    private fun pictureToBitmap(picture: Picture, width: Int, height: Int): Bitmap? {
        val srcW = picture.width
        val srcH = picture.height
        if (srcW <= 0 || srcH <= 0) return null

        val rgb = Picture.create(srcW, srcH, ColorSpace.RGB)
        ColorUtil.getTransform(ColorSpace.YUV420, ColorSpace.RGB).transform(picture, rgb)
        val data = rgb.getPlaneData(0) ?: return null
        val perPixel = data.size / (srcW * srcH)
        if (perPixel < 3) return null

        // 解码高度按 16 对齐（如 444 → 448），裁掉底部填充行
        val cropH = minOf(srcH, height)
        val pixels = IntArray(srcW * cropH)
        var offset = 0
        for (row in 0 until cropH) {
            var o = row * srcW * perPixel
            for (col in 0 until srcW) {
                val r = data[o].toInt() and 0xFF
                val g = data[o + 1].toInt() and 0xFF
                val b = data[o + 2].toInt() and 0xFF
                pixels[offset++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                o += perPixel
            }
        }

        val raw = Bitmap.createBitmap(srcW, cropH, Bitmap.Config.ARGB_8888)
        raw.setPixels(pixels, 0, srcW, 0, 0, srcW, cropH)
        if (srcW == width && cropH == height) return raw
        val scaled = Bitmap.createScaledBitmap(raw, width, height, true)
        if (scaled !== raw) raw.recycle()
        return scaled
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
