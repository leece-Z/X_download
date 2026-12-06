package net.twitterdownload.app.core

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 极简 HTTP 客户端（基于 HttpURLConnection，零第三方依赖）。
 * 仅覆盖本项目需要：GET、跟随 3xx、读文本、流式读取。
 */
object Http {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    class Response(val code: Int, val body: String, val finalUrl: String)

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 20_000,
    ): Response {
        var current = url
        var redirects = 0
        while (true) {
            val conn = open(current, headers, timeoutMs)
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect()
                throw e
            }

            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || redirects++ > 8) {
                    throw IOException("重定向失败（${code}）：$current")
                }
                current = URL(URL(current), location).toString()
                continue
            }

            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            return Response(code, body, current)
        }
    }

    /** 打开一个可供流式读取的连接；调用方负责 disconnect。 */
    fun stream(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): Pair<HttpURLConnection, InputStream> {
        var current = url
        var redirects = 0
        while (true) {
            val conn = open(current, headers, timeoutMs).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || redirects++ > 8) {
                    throw IOException("重定向失败（${code}）：$current")
                }
                current = URL(URL(current), location).toString()
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("HTTP $code: $current")
            }
            return conn to conn.inputStream
        }
    }

    /** 读取二进制（图片等），超过 maxBytes 直接放弃。 */
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 8 * 1024 * 1024,
        timeoutMs: Int = 20_000,
    ): ByteArray? {
        var current = url
        var redirects = 0
        while (true) {
            val conn = open(current, headers, timeoutMs)
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || redirects++ > 8) return null
                current = URL(URL(current), location).toString()
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                return null
            }
            try {
                conn.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            conn.disconnect()
                            return null
                        }
                        out.write(buffer, 0, read)
                    }
                    return out.toByteArray()
                }
            } catch (e: IOException) {
                return null
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }

    private fun open(url: String, headers: Map<String, String>, timeoutMs: Int): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
    }
}
