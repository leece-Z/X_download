package net.twitterdownload.app.download

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 下载任务持久化：支持断点续传与下载列表展示。
 *
 * 状态机：pending → running → done / failed
 * 任何时刻进程被杀，重启后读取记录即可从 bytes 处继续。
 */
data class TaskRecord(
    val key: String,
    val url: String,
    var filename: String,
    var mime: String,
    val tweetId: String,
    val group: String,
    val thumbUrl: String,
    val isGif: Boolean,
    var state: String,
    var bytes: Long,
    var total: Long,
    var uri: String,
    var error: String,
    var updatedAt: Long,
)

object TaskStore {

    private const val FILE_NAME = "downloads.json"

    private var file: File? = null
    private val records = LinkedHashMap<String, TaskRecord>()

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        file = File(context.applicationContext.filesDir, FILE_NAME)
        load()
    }

    @Synchronized
    fun all(): List<TaskRecord> = records.values.sortedByDescending { it.updatedAt }

    @Synchronized
    fun get(key: String): TaskRecord? = records[key]

    @Synchronized
    fun upsert(record: TaskRecord) {
        records[record.key] = record
        save()
    }

    @Synchronized
    fun update(key: String, block: (TaskRecord) -> Unit) {
        val record = records[key] ?: return
        block(record)
        record.updatedAt = System.currentTimeMillis()
        save()
    }

    @Synchronized
    fun remove(keys: Collection<String>): Int {
        var removed = 0
        keys.forEach { key -> if (records.remove(key) != null) removed++ }
        if (removed > 0) save()
        return removed
    }

    @Synchronized
    fun clearFinished(): Int {
        val before = records.size
        records.entries.removeAll { it.value.state == "done" }
        save()
        return before - records.size
    }

    @Synchronized
    fun failedTasks(): List<TaskRecord> =
        records.values.filter { it.state == "failed" || it.state == "pending" || it.state == "cancelled" }

    fun keyFor(url: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(url.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun load() {
        val target = file ?: return
        if (!target.exists()) return
        runCatching {
            val array = JSONArray(target.readText())
            records.clear()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val key = o.optString("key")
                if (key.isBlank()) continue
                records[key] = TaskRecord(
                    key = key,
                    url = o.optString("url"),
                    filename = o.optString("filename"),
                    mime = o.optString("mime"),
                    tweetId = o.optString("tweetId"),
                    group = o.optString("group"),
                    thumbUrl = o.optString("thumbUrl"),
                    isGif = o.optBoolean("isGif"),
                    state = o.optString("state").ifBlank { "pending" },
                    bytes = o.optLong("bytes", 0L),
                    total = o.optLong("total", 0L),
                    uri = o.optString("uri"),
                    error = o.optString("error"),
                    updatedAt = o.optLong("updatedAt", 0L),
                )
            }
        }
    }

    private fun save() {
        val target = file ?: return
        val array = JSONArray()
        records.values.forEach { r ->
            array.put(
                JSONObject().apply {
                    put("key", r.key)
                    put("url", r.url)
                    put("filename", r.filename)
                    put("mime", r.mime)
                    put("tweetId", r.tweetId)
                    put("group", r.group)
                    put("thumbUrl", r.thumbUrl)
                    put("isGif", r.isGif)
                    put("state", r.state)
                    put("bytes", r.bytes)
                    put("total", r.total)
                    put("uri", r.uri)
                    put("error", r.error)
                    put("updatedAt", r.updatedAt)
                },
            )
        }
        runCatching { target.writeText(array.toString()) }
    }
}
