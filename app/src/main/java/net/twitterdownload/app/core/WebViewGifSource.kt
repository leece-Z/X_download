package net.twitterdownload.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.io.File
import java.io.OutputStream
import java.net.URLEncoder
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 用 WebView（Chromium 内核）抽帧后编码 GIF。
 *
 * 为什么需要它：部分 X 视频（如 480x510、SPS 带 frame_cropping）用
 * - MediaMetadataRetriever / MediaExtractor 解不开，
 * - jcodec 能解但色度错（整块偏蓝）。
 * Chromium 对这类视频解码正确（已用 Chrome headless 对照验证），
 * 因此把它作为最可靠的取帧通道。
 */
object WebViewGifSource {

    private const val TAG = "WebViewGif"
    private const val MAX_SAMPLES = 24_000
    private const val EXTRACT_TIMEOUT_SECONDS = 180L

    fun transcode(
        context: Context,
        video: File,
        output: OutputStream,
        maxWidth: Int = 480,
        fps: Int = 12,
        maxFrames: Int = 200,
        isCancelled: () -> Boolean = { false },
    ): Long {
        var outW = 0
        var outH = 0
        val frames = ArrayList<ByteArray>(maxFrames)

        extract(
            context = context,
            video = video,
            maxWidth = maxWidth,
            fps = fps,
            maxFrames = maxFrames,
            isCancelled = isCancelled,
            onSize = { w, h -> outW = w; outH = h },
            onJpeg = { frames.add(it) },
        )

        if (outW <= 0 || outH <= 0) throw IllegalStateException("WebView 未取到视频尺寸")
        if (frames.isEmpty()) throw IllegalStateException("WebView 未抽到帧")

        // 采样调色板
        val samples = IntArray(MAX_SAMPLES)
        var sampleCount = 0
        val step = maxOf(1, frames.size / 12)
        var i = 0
        while (i < frames.size && sampleCount < MAX_SAMPLES) {
            val bmp = BitmapFactory.decodeByteArray(frames[i], 0, frames[i].size)
            if (bmp != null) {
                sampleCount = collectSamples(bmp, samples, sampleCount)
                bmp.recycle()
            }
            i += step
        }
        if (sampleCount <= 0) throw IllegalStateException("GIF 调色板采样为空")

        val palette = GifPalette.build(samples, sampleCount, 256)
        val lut = GifPalette.buildLut(palette, 256)

        val counter = CountingOutputStream(output)
        val encoder = GifEncoder(counter, outW, outH)
        encoder.setPalette(palette, 256)
        encoder.writeHeader()

        val delayCs = (100 / fps).coerceAtLeast(2)
        val indices = ByteArray(outW * outH)
        var emitted = 0

        for (jpeg in frames) {
            if (isCancelled()) throw CancellationException("已取消")
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
            val source = if (bmp.width == outW && bmp.height == outH) {
                bmp
            } else {
                Bitmap.createScaledBitmap(bmp, outW, outH, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            }
            mapToIndices(source, lut, indices)
            source.recycle()
            encoder.addFrame(indices, delayCs)
            emitted++
        }

        if (emitted == 0) throw IllegalStateException("WebView 编码帧为空")
        encoder.finish()
        counter.flush()
        android.util.Log.i(TAG, "encoded frames=$emitted bytes=${counter.count}")
        return counter.count
    }

    // ------------------------------------------------------------------ 抽帧

    private fun extract(
        context: Context,
        video: File,
        maxWidth: Int,
        fps: Int,
        maxFrames: Int,
        isCancelled: () -> Boolean,
        onSize: (Int, Int) -> Unit,
        onJpeg: (ByteArray) -> Unit,
    ) {
        val latch = CountDownLatch(1)
        val handler = Handler(Looper.getMainLooper())
        val webRef = arrayOfNulls<WebView>(1)
        var errorMessage: String? = null

        handler.post {
            try {
                val web = WebView(context)
                webRef[0] = web
                web.settings.apply {
                    javaScriptEnabled = true
                    allowFileAccess = true
                    setAllowFileAccessFromFileURLs(true)
                    setAllowUniversalAccessFromFileURLs(true)
                    blockNetworkImage = true
                    mediaPlaybackRequiresUserGesture = false
                }
                web.addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun size(w: String, h: String) {
                            onSize(w.toIntOrNull() ?: 0, h.toIntOrNull() ?: 0)
                        }

                        @JavascriptInterface
                        fun frame(index: String, dataUrl: String) {
                            decodeDataUrl(dataUrl)?.let(onJpeg)
                        }

                        @JavascriptInterface
                        fun done(count: String, extra: String) {
                            latch.countDown()
                        }

                        @JavascriptInterface
                        fun error(message: String, extra: String) {
                            errorMessage = message
                            latch.countDown()
                        }
                    },
                    "AndroidBridge",
                )

                val src = "file://" + video.absolutePath
                val url = "file:///android_asset/web/gif_extract.html?src=" +
                    URLEncoder.encode(src, "UTF-8") +
                    "&mw=$maxWidth&fps=$fps&max=$maxFrames"
                web.loadUrl(url)
            } catch (e: Exception) {
                errorMessage = "${e.javaClass.simpleName}: ${e.message}"
                latch.countDown()
            }
        }

        val finished = latch.await(EXTRACT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        handler.post { runCatching { webRef[0]?.destroy() } }

        if (!finished) throw IllegalStateException("WebView 抽帧超时")
        if (isCancelled()) throw CancellationException("已取消")
        errorMessage?.let { throw IllegalStateException(it) }
    }

    private fun decodeDataUrl(dataUrl: String): ByteArray? {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return null
        return runCatching {
            Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
        }.getOrNull()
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
