package net.twitterdownload.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.util.Size
import net.twitterdownload.app.core.Http
import net.twitterdownload.app.download.TaskStore
import java.io.ByteArrayOutputStream

/**
 * 缩略图生成：原生解码后转成 data URI 交给前端。
 *
 * 两种来源：
 *  - dataUri      ：本地已下载文件（MediaStore 条目）
 *  - remoteDataUri：解析结果里的远程图片（原生请求，避免 WebView 的网络限制）
 */
object ThumbnailProvider {

    private const val TAG = "XThumb"
    private const val MAX_EDGE = 320

    private val cache = LruCache<String, String>(160)

    // ------------------------------------------------------------ 本地文件

    fun dataUri(context: Context, key: String): String? {
        cache.get(key)?.let { return it }

        TaskStore.init(context)
        val record = TaskStore.get(key)
        if (record == null) {
            Log.w(TAG, "record not found: $key")
            return null
        }
        if (record.uri.isBlank()) {
            Log.w(TAG, "record has no uri: $key")
            return null
        }

        val uri = Uri.parse(record.uri)
        val isVideo = record.mime.startsWith("video")

        var bitmap: Bitmap? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            bitmap = runCatching {
                context.contentResolver.loadThumbnail(uri, Size(MAX_EDGE, MAX_EDGE), null)
            }.onFailure {
                Log.w(TAG, "loadThumbnail failed: ${it.javaClass.simpleName} ${it.message}")
            }.getOrNull()
        }

        if (bitmap == null) {
            bitmap = runCatching {
                if (isVideo) videoFrame(context, uri) else imageThumb(context, uri)
            }.onFailure {
                Log.w(TAG, "decode failed: ${it.javaClass.simpleName} ${it.message}")
            }.getOrNull()
        }
        if (bitmap == null) {
            Log.w(TAG, "no bitmap for $key (${record.mime})")
            return null
        }

        val dataUri = runCatching { encode(bitmap) }.getOrNull()
        bitmap.recycle()
        if (dataUri == null || dataUri.length < 512) {
            Log.w(TAG, "encode failed or empty: $key")
            return null
        }
        cache.put(key, dataUri)
        return dataUri
    }

    // ------------------------------------------------------------ 远程图片

    fun remoteDataUri(url: String): String? {
        cache.get(url)?.let { return it }

        val bytes = Http.getBytes(
            url,
            headers = mapOf("Referer" to "https://x.com/", "Accept" to "image/*"),
            maxBytes = 8 * 1024 * 1024,
            timeoutMs = 20_000,
        )
        if (bytes == null) {
            Log.w(TAG, "download failed: $url")
            return null
        }

        val bitmap = runCatching { decodeSampledBytes(bytes, MAX_EDGE) }.getOrNull()
        if (bitmap == null) {
            Log.w(TAG, "decode failed: $url")
            return null
        }

        val dataUri = runCatching { encode(bitmap) }.getOrNull()
        bitmap.recycle()
        if (dataUri == null || dataUri.length < 512) {
            Log.w(TAG, "encode failed or empty: $url")
            return null
        }
        cache.put(url, dataUri)
        return dataUri
    }

    fun evict(key: String) {
        cache.remove(key)
    }

    // ------------------------------------------------------------------ 内部

    private fun encode(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 72, out)
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun decodeSampledBytes(bytes: ByteArray, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxEdge) sample *= 2

        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun imageThumb(context: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_EDGE) sample *= 2

        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }

    private fun videoFrame(context: Context, uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            runCatching { retriever.release() }
        }
    }
}
