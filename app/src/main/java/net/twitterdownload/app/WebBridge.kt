package net.twitterdownload.app

import android.content.ClipboardManager
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import net.twitterdownload.app.core.DownloadTask
import net.twitterdownload.app.core.TweetLink
import net.twitterdownload.app.core.TweetMedia
import net.twitterdownload.app.core.TweetResolver
import net.twitterdownload.app.download.DownloadService
import net.twitterdownload.app.download.MediaSink
import net.twitterdownload.app.download.TaskStore
import net.twitterdownload.app.ui.FileLocator
import net.twitterdownload.app.ui.Previewer
import net.twitterdownload.app.ui.ThumbnailProvider
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.Executors

/**
 * WebView 与原生层的桥。所有方法立即返回 requestId，结果经 window.__native.onEvent 回推。
 *
 * 说明：账号批量（@handle 时间线）已移除 —— 免密钥无法稳定获取，仅 API 方案可用，
 * 现只保留「链接清单解析」，用户可粘贴任意多条链接。
 */
class WebBridge(private val context: Context) {

    private val executor = Executors.newFixedThreadPool(2)
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    companion object {
        /** 单次入队的任务上限，防止异常调用撑爆服务 */
        private const val MAX_BATCH_TASKS = 500
        private const val TAG_THUMB = "XThumb"

        @Volatile
        private var webViewRef: WeakReference<WebView>? = null

        fun attach(view: WebView) {
            webViewRef = WeakReference(view)
        }

        fun detach() {
            webViewRef = null
        }

        fun emit(type: String, payload: JSONObject) {
            val view = webViewRef?.get() ?: return
            val envelope = JSONObject().put("type", type).put("payload", payload)
            val js = "window.__native && window.__native.onEvent(${JSONObject.quote(envelope.toString())});"
            view.post { runCatching { view.evaluateJavascript(js, null) } }
        }
    }

    // ------------------------------------------------------------------ 解析

    /** 单条解析。 */
    @JavascriptInterface
    fun resolve(input: String): String {
        val requestId = newRequestId()
        executor.execute {
            val result = JSONObject().put("id", requestId)
            try {
                result.put("ok", true).put("data", toJson(TweetResolver.resolve(input)))
            } catch (e: Exception) {
                result.put("ok", false).put("error", e.message ?: "解析失败")
            }
            emit("resolve", result)
        }
        return requestId
    }

    /** 多条链接解析：返回全部推文及其媒体，供前端逐项勾选。 */
    @JavascriptInterface
    fun resolveBatch(input: String): String {
        val requestId = newRequestId()
        executor.execute {
            val tweets = JSONArray()
            val errors = JSONArray()
            val ids = runCatching { TweetLink.extractIds(input) }.getOrDefault(emptyList())
            if (ids.isEmpty()) {
                emit(
                    "resolveBatch",
                    JSONObject().put("id", requestId).put("ok", false)
                        .put("error", "没有识别到推文链接或 ID"),
                )
                return@execute
            }
            ids.forEach { id ->
                try {
                    tweets.put(toJson(TweetResolver.resolve(id)))
                } catch (e: Exception) {
                    errors.put(JSONObject().put("id", id).put("error", e.message ?: "解析失败"))
                }
            }
            emit(
                "resolveBatch",
                JSONObject().put("id", requestId).put("ok", true)
                    .put("tweets", tweets).put("errors", errors),
            )
        }
        return requestId
    }

    // ------------------------------------------------------------------ 下载

    @JavascriptInterface
    fun download(payload: String): String {
        val requestId = newRequestId()
        executor.execute {
            try {
                val arr = JSONArray(payload)
                if (arr.length() > MAX_BATCH_TASKS) {
                    emit(
                        "download",
                        JSONObject().put("id", requestId).put("ok", false)
                            .put("error", "单次任务过多（上限 $MAX_BATCH_TASKS）"),
                    )
                    return@execute
                }
                val tasks = mutableListOf<DownloadTask>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("url")
                    if (url.isBlank()) continue
                    val kind = o.optString("kind")
                    android.util.Log.i(
                        "XDownload",
                        "download item kind=$kind gifByUrl=${url.contains("/tweet_video/")} url=$url",
                    )
                    tasks += DownloadTask(
                        url = url,
                        filename = o.optString("filename").ifBlank { "media_$i" },
                        mime = o.optString("mime").ifBlank { "application/octet-stream" },
                        tweetId = o.optString("tweetId"),
                        group = o.optString("group"),
                        thumbUrl = o.optString("thumbUrl"),
                        // X 的动图直链固定落在 /tweet_video/ 下，作为 kind 缺失时的兜底判断
                        isGif = kind == "gif" || url.contains("/tweet_video/"),
                    )
                }
                DownloadService.start(context, tasks)
                emit(
                    "download",
                    JSONObject().put("id", requestId).put("ok", true).put("count", tasks.size),
                )
            } catch (e: Exception) {
                emit(
                    "download",
                    JSONObject().put("id", requestId).put("ok", false).put("error", e.message ?: "启动下载失败"),
                )
            }
        }
        return requestId
    }

    @JavascriptInterface
    fun cancelDownloads(): Boolean {
        DownloadService.stop(context)
        return true
    }

    /** 批量生成缩略图（base64 data URI），避免 WebView 直接读取 content://。 */
    @JavascriptInterface
    fun loadThumbnails(keysJson: String): String {
        val requestId = newRequestId()
        executor.execute {
            val map = JSONObject()
            runCatching {
                val keys = JSONArray(keysJson)
                for (i in 0 until keys.length()) {
                    val key = keys.optString(i)
                    if (key.isBlank()) continue
                    ThumbnailProvider.dataUri(context, key)?.let { map.put(key, it) }
                }
            }.onFailure { android.util.Log.w(TAG_THUMB, "batch failed: ${it.message}") }
            emit("thumbnails", JSONObject().put("id", requestId).put("ok", true).put("map", map))
        }
        return requestId
    }

    /** 批量生成远程图片缩略图（解析结果用），避免 WebView 直接请求图片 CDN。 */
    @JavascriptInterface
    fun loadRemoteThumbs(payloadJson: String): String {
        val requestId = newRequestId()
        executor.execute {
            val map = JSONObject()
            runCatching {
                val items = JSONArray(payloadJson)
                for (i in 0 until items.length()) {
                    val o = items.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val url = o.optString("url")
                    if (id.isBlank() || url.isBlank()) continue
                    ThumbnailProvider.remoteDataUri(url)?.let { map.put(id, it) }
                }
            }.onFailure { android.util.Log.w(TAG_THUMB, "remote batch failed: ${it.message}") }
            emit("remoteThumbs", JSONObject().put("id", requestId).put("ok", true).put("map", map))
        }
        return requestId
    }

    /** 应用内预览：只显示媒体本身。 */
    @JavascriptInterface
    fun previewTask(key: String): Boolean {
        TaskStore.init(context)
        val record = TaskStore.get(key) ?: return false
        if (record.uri.isBlank()) return false
        val activity = context as? android.app.Activity ?: return false
        activity.runOnUiThread {
            Previewer.show(activity, record.uri, record.mime)
        }
        return true
    }

    /** 跳转到文件所在文件夹（失败则用系统应用打开文件）。 */
    @JavascriptInterface
    fun openTaskLocation(key: String): Boolean {
        TaskStore.init(context)
        val record = TaskStore.get(key) ?: return false
        val activity = context as? android.app.Activity ?: return false
        val isVideo = record.mime.startsWith("video")
        val dir = prefs.getString(if (isVideo) "moviesDir" else "picturesDir", "").orEmpty()
            .ifBlank { if (isVideo) MediaSink.DEFAULT_MOVIES_DIR else MediaSink.DEFAULT_PICTURES_DIR }

        activity.runOnUiThread {
            if (!FileLocator.openDirectory(activity, dir)) {
                FileLocator.openFile(activity, record.uri, record.mime)
            }
        }
        return true
    }

    // -------------------------------------------------------------- 下载列表

    @JavascriptInterface
    fun getTasks(): String {
        TaskStore.init(context)
        val array = JSONArray()
        TaskStore.all().forEach { r ->
            array.put(
                JSONObject().apply {
                    put("key", r.key)
                    put("filename", r.filename)
                    put("url", r.url)
                    put("state", r.state)
                    put("bytes", r.bytes)
                    put("total", r.total)
                    put("uri", r.uri)
                    put("error", r.error)
                    put("tweetId", r.tweetId)
                    put("group", r.group)
                    put("thumbUrl", r.thumbUrl)
                    put("percent", if (r.total > 0) (r.bytes * 100 / r.total).toInt() else -1)
                    put("updatedAt", r.updatedAt)
                },
            )
        }
        return array.toString()
    }

    /** 已下载完成的 URL 集合，用于前端重复下载检测。 */
    @JavascriptInterface
    fun getCompletedUrls(): String {
        TaskStore.init(context)
        val array = JSONArray()
        TaskStore.all().filter { it.state == "done" }.forEach { array.put(it.url) }
        return array.toString()
    }

    @JavascriptInterface
    fun retryFailed(): Int {
        TaskStore.init(context)
        val failed = TaskStore.failedTasks().filter { it.url.isNotBlank() }
        if (failed.isEmpty()) return 0
        DownloadService.start(
            context,
            failed.map {
                DownloadTask(it.url, it.filename, it.mime, it.tweetId, it.group, it.thumbUrl, it.isGif)
            },
        )
        return failed.size
    }

    /** 单条重试（沿用已下载字节续传）。 */
    @JavascriptInterface
    fun retryTask(key: String): Boolean {
        TaskStore.init(context)
        val record = TaskStore.get(key) ?: return false
        if (record.url.isBlank()) return false
        DownloadService.start(
            context,
            listOf(
                DownloadTask(
                    record.url,
                    record.filename,
                    record.mime,
                    record.tweetId,
                    record.group,
                    record.thumbUrl,
                    record.isGif,
                ),
            ),
        )
        return true
    }

    /** 按媒体 URL 重试（解析页状态点用）。 */
    @JavascriptInterface
    fun retryTaskByUrl(url: String): Boolean {
        if (url.isBlank()) return false
        TaskStore.init(context)
        return retryTask(TaskStore.keyFor(url))
    }

    /** URL → 任务状态的映射，供解析页显示状态圆点。 */
    @JavascriptInterface
    fun getTaskStates(): String {
        TaskStore.init(context)
        val map = JSONObject()
        TaskStore.all().forEach { r ->
            if (r.url.isNotBlank()) map.put(r.url, r.state)
        }
        return map.toString()
    }

    @JavascriptInterface
    fun deleteTasks(keysJson: String, deleteFiles: Boolean): Int {
        TaskStore.init(context)
        val keys = runCatching {
            val array = JSONArray(keysJson)
            (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())

        var files = 0
        if (deleteFiles) {
            keys.forEach { key ->
                val uri = TaskStore.get(key)?.uri.orEmpty()
                if (uri.isNotBlank()) {
                    MediaSink.deleteMedia(context, uri)
                    files++
                }
            }
        }
        val removed = TaskStore.remove(keys)
        emit(
            "tasksDeleted",
            JSONObject().put("removed", removed).put("files", files),
        )
        return removed
    }

    @JavascriptInterface
    fun clearFinished(): Int {
        TaskStore.init(context)
        return TaskStore.clearFinished()
    }

    // ------------------------------------------------------------------ 其他

    /** 是否已获得读取媒体权限（缩略图/预览的前提）。 */
    @JavascriptInterface
    fun hasMediaPermission(): Boolean {
        val granted = { p: String ->
            context.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (granted(android.Manifest.permission.READ_MEDIA_IMAGES)) return true
            // Android 14「选择部分照片」也算已授权
            if (android.os.Build.VERSION.SDK_INT >= 34 &&
                granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
            ) {
                return true
            }
            return false
        }
        return granted(android.Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    @JavascriptInterface
    fun readClipboard(): String {
        // 剪贴板读取放到主线程，避免桥线程没有窗口焦点时拿到空值
        val latch = java.util.concurrent.CountDownLatch(1)
        var text = ""
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            text = runCatching {
                val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = manager.primaryClip
                if (clip == null || clip.itemCount == 0) "" else clip.getItemAt(0).coerceToText(context).toString()
            }.getOrDefault("")
            latch.countDown()
        }
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return text
    }

    @JavascriptInterface
    fun getSettings(): String = JSONObject().apply {
        put("picturesDir", prefs.getString("picturesDir", MediaSink.DEFAULT_PICTURES_DIR).orEmpty().trimEnd('/'))
        put("moviesDir", prefs.getString("moviesDir", MediaSink.DEFAULT_MOVIES_DIR).orEmpty().trimEnd('/'))
        put("version", BuildConfig.VERSION_NAME)
    }.toString()

    @JavascriptInterface
    fun saveSettings(json: String): Boolean = runCatching {
        val o = JSONObject(json)
        prefs.edit().apply {
            if (o.has("picturesDir")) putString("picturesDir", MediaSink.normalizeDir(o.optString("picturesDir")))
            if (o.has("moviesDir")) putString("moviesDir", MediaSink.normalizeDir(o.optString("moviesDir")))
        }.apply()
        true
    }.getOrDefault(false)

    // -------------------------------------------------------------------- 内部

    private fun newRequestId(): String = UUID.randomUUID().toString().take(8)

    private fun toJson(media: TweetMedia): JSONObject = JSONObject().apply {
        put("tweetId", media.tweetId)
        put("author", media.author)
        put("authorName", media.authorName)
        put("text", media.text)
        put("resolver", media.resolver)
        put(
            "items",
            JSONArray().apply {
                media.items.forEach { item ->
                    put(
                        JSONObject()
                            .put("kind", item.kind)
                            .put("url", item.url)
                            .put("mime", item.mime)
                            .put("filename", item.filename)
                            .put("thumbUrl", item.thumbUrl),
                    )
                }
            },
        )
    }
}
