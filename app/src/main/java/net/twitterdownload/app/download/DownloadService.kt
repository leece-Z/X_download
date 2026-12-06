package net.twitterdownload.app.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import net.twitterdownload.app.R
import net.twitterdownload.app.WebBridge
import net.twitterdownload.app.core.DownloadTask
import net.twitterdownload.app.core.GifTranscoder
import net.twitterdownload.app.core.Http
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 前台下载服务：3 并发、断点续传、状态持久化。
 *
 * 续传规则：
 *  - 普通文件：Range: bytes=N- → 服务端返回 206 时以追加模式写入原 MediaStore 条目
 *  - HLS：分片流不支持续传，重新开始时删除旧条目重下
 */
class DownloadService : Service() {

    companion object {
        const val ACTION_START = "net.twitterdownload.action.START"
        const val ACTION_STOP = "net.twitterdownload.action.STOP"
        const val EXTRA_TASKS = "tasks"

        private const val CHANNEL_ID = "download"
        private const val NOTIF_ID = 1001

        fun start(context: Context, tasks: List<DownloadTask>) {
            if (tasks.isEmpty()) return
            val payload = JSONArray().apply {
                tasks.forEach { t ->
                    put(
                        JSONObject().apply {
                            put("url", t.url)
                            put("filename", t.filename)
                            put("mime", t.mime)
                            put("tweetId", t.tweetId)
                            put("group", t.group)
                            put("thumbUrl", t.thumbUrl)
                            put("isGif", t.isGif)
                        },
                    )
                }
            }
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASKS, payload.toString())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, DownloadService::class.java).apply { action = ACTION_STOP })
        }
    }

    private val pool = Executors.newFixedThreadPool(3)
    private val total = AtomicInteger(0)
    private val finished = AtomicInteger(0)
    private val failed = AtomicInteger(0)

    @Volatile
    private var cancelled = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        TaskStore.init(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TaskStore.init(this)

        if (intent?.action == ACTION_STOP) {
            cancelled = true
            WebBridge.emit("batch", JSONObject().put("state", "cancelled"))
            stopSelf()
            return START_NOT_STICKY
        }

        val tasks = parseTasks(intent?.getStringExtra(EXTRA_TASKS))
        if (tasks.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        cancelled = false
        total.set(tasks.size)
        finished.set(0)
        failed.set(0)
        startForegroundCompat(buildNotification("准备处理 ${tasks.size} 个文件", tasks.size, 0))
        WebBridge.emit("batch", JSONObject().put("state", "started").put("total", tasks.size))

        tasks.forEach { task -> pool.execute { runTask(task) } }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelled = true
        pool.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 任务

    private fun runTask(task: DownloadTask) {
        val key = TaskStore.keyFor(task.url)
        val existing = TaskStore.get(key)

        // GIF 任务若历史记录里存的是 mp4，则不算完成，需要重新转码
        val gifNeedsRedo = (task.isGif || task.url.contains("/tweet_video/")) &&
            existing?.mime != "image/gif"
        if (existing != null && existing.state == "done" && !gifNeedsRedo) {
            finished.incrementAndGet()
            WebBridge.emit("task", payload(existing, "done").put("skipped", true))
            updateProgressNotification()
            return
        }

        val rec = existing ?: TaskRecord(
            key = key,
            url = task.url,
            filename = task.filename,
            mime = task.mime,
            tweetId = task.tweetId,
            group = task.group,
            thumbUrl = task.thumbUrl,
            isGif = task.isGif,
            state = "pending",
            bytes = 0L,
            total = 0L,
            uri = "",
            error = "",
            updatedAt = System.currentTimeMillis(),
        ).also { TaskStore.upsert(it) }
        rec.state = "running"
        rec.error = ""
        rec.updatedAt = System.currentTimeMillis()
        TaskStore.upsert(rec)
        WebBridge.emit("task", payload(rec, "running"))

        val isHls = task.mime.contains("mpegurl") || task.url.contains(".m3u8", true)
        var handle: MediaSink.Handle? = null

        try {
            if (cancelled) throw CancellationException("已取消")

            android.util.Log.i(
                "XDownload",
                "runTask isGif=${task.isGif} recIsGif=${rec.isGif} hls=$isHls url=${task.url}",
            )
            if ((task.isGif || rec.isGif) && !isHls) {
                // X 的 animated_gif 源文件是无音轨 mp4，先下到缓存再本地转码成 .gif
                downloadGif(task, rec)
            } else {
                if (!isHls) {
                    handle = resumeIfPossible(task, rec)
                }

                if (handle == null) {
                    if (rec.uri.isNotBlank()) {
                        MediaSink.deleteMedia(this, rec.uri)
                        rec.uri = ""
                        rec.bytes = 0L
                        rec.total = 0L
                    }
                    val name = if (isHls && rec.filename.endsWith(".m3u8", true)) {
                        rec.filename.dropLast(5) + ".ts"
                    } else {
                        rec.filename
                    }
                    val mime = if (isHls) "video/mp2t" else task.mime
                    val dir = mediaDir(if (isHls) "video/mp4" else task.mime)
                    val fresh = MediaSink.create(this, name, mime, dir)
                    rec.filename = name
                    rec.uri = fresh.uriString
                    TaskStore.upsert(rec)
                    handle = fresh
                    if (isHls) downloadHls(task, fresh, rec) else downloadDirect(task, fresh, rec)
                }

                val ready = handle ?: throw IllegalStateException("输出目标创建失败")
                ready.commit()
            }
            rec.state = "done"
            // 保留 downloadGif 写入的提示（如转码失败回退成 MP4）
            if (rec.total <= 0) rec.total = rec.bytes
            rec.updatedAt = System.currentTimeMillis()
            TaskStore.upsert(rec)
            finished.incrementAndGet()
            WebBridge.emit("task", payload(rec, "done"))
        } catch (e: Exception) {
            handle?.flushAndClose()
            val isCancel = e is CancellationException
            rec.state = if (isCancel) "cancelled" else "failed"
            rec.error = if (isCancel) "" else humanize(e)
            rec.updatedAt = System.currentTimeMillis()
            TaskStore.upsert(rec)
            finished.incrementAndGet()
            failed.incrementAndGet()
            WebBridge.emit(
                "task",
                payload(rec, if (isCancel) "cancelled" else "failed").put("error", rec.error),
            )
        } finally {
            updateProgressNotification()
        }
    }

    /** 返回非空表示已接管续传并写完。 */
    private fun resumeIfPossible(task: DownloadTask, rec: TaskRecord): MediaSink.Handle? {
        if (rec.bytes <= 0 || rec.uri.isBlank()) return null

        val headers = mapOf(
            "Referer" to "https://x.com/",
            "Accept" to "*/*",
            "Range" to "bytes=${rec.bytes}-",
        )
        val pair = runCatching { Http.stream(task.url, headers, 30_000) }.getOrNull() ?: return null
        val (conn, input) = pair

        if (conn.responseCode != 206) {
            runCatching { input.close() }
            runCatching { conn.disconnect() }
            return null
        }

        val handle = MediaSink.openForResume(this, rec.uri, task.mime)
        if (handle == null) {
            runCatching { input.close() }
            runCatching { conn.disconnect() }
            return null
        }

        val remaining = conn.contentLengthLong
        if (remaining > 0) rec.total = rec.bytes + remaining

        try {
            copyToSink(input, handle.output, task, rec)
        } finally {
            runCatching { input.close() }
            runCatching { conn.disconnect() }
        }
        return handle
    }

    private fun downloadDirect(task: DownloadTask, handle: MediaSink.Handle, rec: TaskRecord) {
        val headers = mapOf("Referer" to "https://x.com/", "Accept" to "*/*")
        val (conn, input) = Http.stream(task.url, headers, 30_000)
        try {
            val length = conn.contentLengthLong
            if (length > 0) rec.total = rec.bytes + length
            copyToSink(input, handle.output, task, rec)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** GIF 专用：mp4 先落缓存（支持 Range 续传），再转码写入 MediaStore 的 .gif 条目。 */
    private fun downloadGif(task: DownloadTask, rec: TaskRecord) {
        // 旧记录可能是 mp4，先清掉再重新生成
        if (rec.uri.isNotBlank() && rec.mime != "image/gif") {
            MediaSink.deleteMedia(this, rec.uri)
            rec.uri = ""
            rec.bytes = 0L
            rec.total = 0L
            TaskStore.upsert(rec)
        }

        val tempDir = File(cacheDir, "gif_tmp").apply { mkdirs() }
        val temp = File(tempDir, "${rec.key}.mp4")

        var existing = if (temp.exists()) temp.length() else 0L
        if (existing > 0 && rec.bytes != existing) rec.bytes = existing
        var restarted = false

        while (true) {
            val headers = mutableMapOf("Referer" to "https://x.com/", "Accept" to "*/*")
            if (existing > 0) headers["Range"] = "bytes=$existing-"
            val (conn, input) = Http.stream(task.url, headers, 30_000)
            val code = conn.responseCode

            if (existing > 0 && code != 206 && !restarted) {
                runCatching { input.close() }
                runCatching { conn.disconnect() }
                temp.delete()
                existing = 0
                rec.bytes = 0
                restarted = true
                continue
            }
            if (code !in 200..299) {
                runCatching { input.close() }
                runCatching { conn.disconnect() }
                throw IOException("HTTP $code")
            }

            val length = conn.contentLengthLong
            if (length > 0) rec.total = existing + length
            try {
                FileOutputStream(temp, existing > 0).use { out ->
                    copyToSink(input, out, task, rec)
                }
            } finally {
                runCatching { input.close() }
                runCatching { conn.disconnect() }
            }
            break
        }

        if (cancelled) throw CancellationException("已取消")
        if (!temp.exists() || temp.length() <= 0) throw IllegalStateException("临时视频为空")

        val gifName = gifFileName(task.filename)
        val handle = MediaSink.create(this, gifName, "image/gif", mediaDir("image/jpeg"))
        rec.filename = gifName
        rec.mime = "image/gif"
        rec.uri = handle.uriString
        TaskStore.upsert(rec)

        var engine = "unknown"
        var note = ""
        try {
            val written = GifTranscoder.transcode(
                video = temp,
                output = handle.output,
                context = this,
                isCancelled = { cancelled },
                onEngine = { engine = it },
                onNote = { note = it },
            )
            rec.bytes = written
            rec.total = written
            // 记录实际解码引擎（及首选失败原因），便于定位颜色/性能问题
            rec.error = "转码引擎：$engine" + if (note.isNotBlank()) " · $note" else ""
            handle.commit()
        } catch (e: CancellationException) {
            handle.abort()
            throw e
        } catch (e: Exception) {
            android.util.Log.w("GifTranscode", "transcode failed: ${e.javaClass.simpleName} ${e.message}")
            handle.abort()
            // 转码失败兜底：保留原始 mp4，至少让用户拿到文件
            fallbackToMp4(rec, temp, gifName)
        } finally {
            temp.delete()
        }
    }

    /** GIF 转码失败时，把已下载的 mp4 存到视频目录。 */
    private fun fallbackToMp4(rec: TaskRecord, temp: File, gifName: String) {
        if (!temp.exists() || temp.length() <= 0) return
        val mp4Name = gifName.substringBeforeLast('.') + ".mp4"
        val fallback = runCatching {
            MediaSink.create(this, mp4Name, "video/mp4", mediaDir("video/mp4"))
        }.getOrNull() ?: return

        try {
            temp.inputStream().use { input ->
                input.copyTo(fallback.output, 64 * 1024)
            }
            fallback.commit()
            rec.filename = mp4Name
            rec.mime = "video/mp4"
            rec.uri = fallback.uriString
            rec.bytes = temp.length()
            rec.total = rec.bytes
            rec.error = "GIF 转码失败，已保存为 MP4"
            TaskStore.upsert(rec)
        } catch (e: Exception) {
            fallback.abort()
        }
    }

    private fun gifFileName(name: String): String {
        val base = name.substringBeforeLast('.', name)
        return if (base.endsWith(".gif", true)) base else "$base.gif"
    }

    private fun copyToSink(input: InputStream, output: OutputStream, task: DownloadTask, rec: TaskRecord) {
        val buffer = ByteArray(64 * 1024)
        var lastEmit = 0L
        var lastPersist = System.currentTimeMillis()
        while (true) {
            if (cancelled) throw CancellationException("已取消")
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            rec.bytes += read
            val now = System.currentTimeMillis()
            if (now - lastEmit >= 300) {
                lastEmit = now
                WebBridge.emit("task", payload(rec, "progress"))
            }
            if (now - lastPersist >= 3000) {
                lastPersist = now
                TaskStore.upsert(rec)
            }
        }
        TaskStore.upsert(rec)
        WebBridge.emit("task", payload(rec, "progress"))
    }

    /** HLS：优先选最高码率变体，逐段下载拼接到同一个输出文件（不支持分片续传）。 */
    private fun downloadHls(task: DownloadTask, handle: MediaSink.Handle, rec: TaskRecord) {
        val headers = mapOf("Referer" to "https://x.com/", "Accept" to "*/*")
        var playlistUrl = task.url
        var text = Http.get(playlistUrl, headers).body

        if (text.contains("#EXT-X-STREAM-INF")) {
            val lines = text.lineSequence().map { it.trim() }.toList()
            var bestBandwidth = -1
            var bestUri: String? = null
            for (i in lines.indices) {
                if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
                val bandwidth = Regex("""BANDWIDTH=(\d+)""")
                    .find(lines[i])?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val uri = lines.getOrNull(i + 1) ?: continue
                if (uri.isNotEmpty() && !uri.startsWith("#") && bandwidth > bestBandwidth) {
                    bestBandwidth = bandwidth
                    bestUri = uri
                }
            }
            if (bestUri != null) {
                playlistUrl = absolute(playlistUrl, bestUri)
                text = Http.get(playlistUrl, headers).body
            }
        }

        val segments = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        require(segments.isNotEmpty()) { "m3u8 中没有可下载的分片" }

        var done = 0L
        segments.forEach { seg ->
            if (cancelled) throw CancellationException("已取消")
            val (conn, input) = Http.stream(absolute(playlistUrl, seg), headers, 30_000)
            try {
                input.use { inp ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled) throw CancellationException("已取消")
                        val read = inp.read(buffer)
                        if (read < 0) break
                        handle.output.write(buffer, 0, read)
                        rec.bytes += read
                    }
                }
            } finally {
                runCatching { conn.disconnect() }
            }
            done++
            rec.total = segments.size.toLong()
            WebBridge.emit("task", payload(rec, "progress"))
        }
        TaskStore.upsert(rec)
    }

    private fun absolute(base: String, ref: String): String =
        runCatching { java.net.URI(base).resolve(ref).toString() }.getOrElse { ref }

    /** 把底层异常翻成能指导操作的提示。 */
    private fun humanize(e: Exception): String {
        val message = e.message.orEmpty()
        return when {
            e is UnknownHostException || message.contains("Unable to resolve host", true) ->
                "域名解析失败，请检查网络或 DNS"
            message.contains("reset", true) || message.contains("ECONNRESET", true) ->
                "连接被重置，可稍后重试（已保留进度，支持续传）"
            e is SocketTimeoutException || message.contains("timeout", true) || message.contains("timed out", true) ->
                "连接超时，可稍后重试（已保留进度，支持续传）"
            message.contains("HTTP 403") || message.contains("HTTP 401") ->
                "媒体链接已失效或被拒绝（HTTP 403/401）"
            else -> message.ifBlank { e.javaClass.simpleName }
        }
    }

    // ---------------------------------------------------------------- 通知/事件

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_download),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_download_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, max: Int, progress: Int): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notify)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (max > 0) builder.setProgress(max, progress, false)
        return builder.build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateProgressNotification() {
        val done = finished.get()
        val all = total.get()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification("已完成 $done/$all，失败 ${failed.get()}", all, done))
        if (done >= all && all > 0) {
            WebBridge.emit(
                "batch",
                JSONObject().put("state", "finished").put("total", all).put("failed", failed.get()),
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun payload(rec: TaskRecord, state: String): JSONObject = JSONObject()
        .put("state", state)
        .put("key", rec.key)
        .put("filename", rec.filename)
        .put("url", rec.url)
        .put("tweetId", rec.tweetId)
        .put("group", rec.group)
        .put("bytes", rec.bytes)
        .put("total", rec.total)
        .put("percent", if (rec.total > 0) (rec.bytes * 100 / rec.total).toInt() else -1)

    /** 目录取自设置，默认 Download/Twitter_download/{pictures,movies}。 */
    private fun mediaDir(mime: String): String {
        val isVideo = mime.startsWith("video")
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val key = if (isVideo) "moviesDir" else "picturesDir"
        val fallback = if (isVideo) MediaSink.DEFAULT_MOVIES_DIR else MediaSink.DEFAULT_PICTURES_DIR
        return prefs.getString(key, "").orEmpty().ifBlank { fallback }
    }

    private fun parseTasks(json: String?): List<DownloadTask> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = o.optString("url")
                if (url.isBlank()) return@mapNotNull null
                DownloadTask(
                    url = url,
                    filename = o.optString("filename").ifBlank { "media_${System.currentTimeMillis()}" },
                    mime = o.optString("mime").ifBlank { "application/octet-stream" },
                    tweetId = o.optString("tweetId"),
                    group = o.optString("group"),
                    thumbUrl = o.optString("thumbUrl"),
                    isGif = o.optBoolean("isGif"),
                )
            }
        }.getOrElse { emptyList() }
    }
}
