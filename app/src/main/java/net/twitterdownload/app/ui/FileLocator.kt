package net.twitterdownload.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/**
 * 跳转到文件所在位置。
 *
 * Android 没有「在文件管理器中选中某文件」的通用 API，这里按可靠性降级：
 *  1. 用 SAF 目录 URI 打开所在文件夹（DocumentsUI / 多数文件管理器支持）
 *  2. 打不开目录时，直接用系统应用打开该文件
 */
object FileLocator {

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    fun openDirectory(context: Context, relativeDir: String): Boolean {
        val dir = relativeDir.trim().trim('/')
        if (dir.isBlank()) return false
        return runCatching {
            val uri = DocumentsContract.buildDocumentUri(
                EXTERNAL_STORAGE_AUTHORITY,
                "primary:$dir",
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openFile(context: Context, uriString: String, mime: String): Boolean {
        if (uriString.isBlank()) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriString), mime.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
