package net.twitterdownload.app.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * 落盘到用户指定目录（默认 Download/Twitter_download/{pictures,movies}）。
 *
 * - Android 10+：MediaStore.Downloads + RELATIVE_PATH，无需存储权限，文件管理器可见
 * - Android 8/9 ：外部存储 Download 目录 + MediaScanner（需要 WRITE_EXTERNAL_STORAGE）
 *
 * 续传：未完成条目保持 IS_PENDING=1，续传时以追加模式打开同一 Uri。
 */
object MediaSink {

    const val DEFAULT_PICTURES_DIR = "Download/Twitter_download/pictures"
    const val DEFAULT_MOVIES_DIR = "Download/Twitter_download/movies"

    class Handle internal constructor(
        private val context: Context,
        private val uri: Uri?,
        private val file: File?,
        private val mime: String,
        val output: OutputStream,
    ) {
        private var closed = false

        val uriString: String get() = uri?.toString().orEmpty()

        val absolutePath: String get() = file?.absolutePath.orEmpty()

        fun commit() {
            if (closed) return
            closed = true
            runCatching { output.flush() }
            runCatching { output.close() }
            val legacyFile = file
            val pendingUri = uri
            if (legacyFile != null) {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(legacyFile.absolutePath),
                    arrayOf(mime),
                    null,
                )
            } else if (pendingUri != null) {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                runCatching { context.contentResolver.update(pendingUri, values, null, null) }
            }
        }

        /** 失败/暂停：保留已下载字节，供下次续传。 */
        fun flushAndClose() {
            if (closed) return
            closed = true
            runCatching { output.flush() }
            runCatching { output.close() }
        }

        fun abort() {
            if (closed) return
            closed = true
            runCatching { output.close() }
            val pendingUri = uri
            val legacyFile = file
            if (legacyFile != null) {
                runCatching { legacyFile.delete() }
            } else if (pendingUri != null) {
                runCatching { context.contentResolver.delete(pendingUri, null, null) }
            }
        }
    }

    fun create(context: Context, filename: String, mime: String, relativeDir: String): Handle {
        val dir = normalizeDir(relativeDir)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("无法创建媒体条目：$dir/$filename")
            val out = context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("无法打开输出流：$dir/$filename")
            Handle(context, uri, null, mime, out)
        } else {
            @Suppress("DEPRECATION")
            val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val sub = dir.removePrefix("Download/").removePrefix("Download")
            val folder = File(base, sub)
            if (!folder.exists() && !folder.mkdirs()) {
                throw IllegalStateException("无法创建目录：${folder.absolutePath}")
            }
            val target = uniqueFile(folder, filename)
            Handle(context, Uri.fromFile(target), target, mime, FileOutputStream(target))
        }
    }

    /** 续传：以追加模式打开已存在的条目。 */
    fun openForResume(context: Context, uriString: String, mime: String): Handle? {
        if (uriString.isBlank()) return null
        return runCatching {
            val uri = Uri.parse(uriString)
            if (uri.scheme == "file") {
                val file = File(uri.path ?: return@runCatching null)
                if (!file.exists()) return@runCatching null
                Handle(context, uri, file, mime, FileOutputStream(file, true))
            } else {
                val out = context.contentResolver.openOutputStream(uri, "wa") ?: return@runCatching null
                Handle(context, uri, null, mime, out)
            }
        }.getOrNull()
    }

    fun deleteMedia(context: Context, uriString: String) {
        if (uriString.isBlank()) return
        val uri = Uri.parse(uriString)
        if (uri.scheme == "file") {
            uri.path?.let { runCatching { File(it).delete() } }
        } else {
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    fun normalizeDir(input: String): String {
        var dir = input.trim().replace('\\', '/')
        while (dir.startsWith("/")) dir = dir.removePrefix("/")
        while (dir.endsWith("/")) dir = dir.dropLast(1)
        if (dir.isBlank()) return DEFAULT_PICTURES_DIR
        return "$dir/"
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (candidate.exists()) {
            val newName = if (ext.isEmpty()) "$stem($i)" else "$stem($i).$ext"
            candidate = File(dir, newName)
            i++
        }
        return candidate
    }
}
