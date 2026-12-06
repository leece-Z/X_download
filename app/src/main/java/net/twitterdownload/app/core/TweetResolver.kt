package net.twitterdownload.app.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 推文媒体解析：三级 fallback。
 *  1. fxtwitter   —— 结构化最好，图片/视频/gif 都给直链
 *  2. syndication —— X 官方公开嵌入接口
 *  3. vxtwitter   —— 再兜底
 *
 * 注意：这里只取「公开可见」的推文媒体。受保护账号 / 需登录内容无法通过公开接口拿到。
 */
object TweetResolver {

    fun resolve(input: String): TweetMedia {
        val id = TweetLink.extractId(input)
            ?: throw IllegalArgumentException("无法从输入中识别推文 ID：$input")

        val failures = mutableListOf<String>()
        for ((name, fn) in resolvers) {
            try {
                fn(id)?.let { return it }
            } catch (e: Exception) {
                failures += "$name: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw IllegalStateException("解析失败，已尝试全部数据源。${failures.joinToString("；")}")
    }

    private val resolvers: List<Pair<String, (String) -> TweetMedia?>> = listOf(
        "fxtwitter" to ::fromFxTwitter,
        "syndication" to ::fromSyndication,
        "vxtwitter" to ::fromVxTwitter,
    )

    // ---------------------------------------------------------------- fxtwitter

    private fun fromFxTwitter(id: String): TweetMedia? {
        val resp = Http.get("https://api.fxtwitter.com/status/$id")
        if (resp.code != 200) return null
        val root = runCatching { JSONObject(resp.body) }.getOrNull() ?: return null
        if (root.optInt("code", 0) != 200) return null

        val tweet = root.optJSONObject("tweet") ?: return null
        val authorObj = tweet.optJSONObject("author")
        val screen = authorObj?.optString("screen_name").orEmpty()
        val display = authorObj?.optString("name").orEmpty()
        val text = tweet.optString("text").orEmpty()

        val items = mutableListOf<MediaItem>()
        val all = tweet.optJSONObject("media")?.optJSONArray("all") ?: JSONArray()
        for (i in 0 until all.length()) {
            val m = all.optJSONObject(i) ?: continue
            when (m.optString("type")) {
                "photo" -> {
                    val url = m.optString("url").ifBlank { m.optString("thumbnail_url") }
                    if (url.isNotBlank()) {
                        items += MediaItem(
                            "photo", url, mimeFor(url, "image/jpeg"),
                            fileName(screen, id, items.size, url, "jpg"),
                            thumbUrl = url,
                        )
                    }
                }
                "video", "gif" -> {
                    val url = bestVariant(m.optJSONArray("variants")) ?: m.optString("url")
                    if (url.isNotBlank()) {
                        items += MediaItem(
                            m.optString("type"), url, mimeFor(url, "video/mp4"),
                            fileName(screen, id, items.size, url, "mp4"),
                            thumbUrl = m.optString("thumbnail_url"),
                        )
                    }
                }
            }
        }
        return TweetMedia(id, screen, display, text, items, "fxtwitter")
    }

    // -------------------------------------------------------------- syndication

    private fun fromSyndication(id: String): TweetMedia? {
        val token = syndicationToken(id)
        val url = "https://cdn.syndication.twimg.com/tweet-result?id=$id&token=$token&lang=en"
        val resp = Http.get(url, headers = mapOf("Accept" to "application/json"))
        if (resp.code != 200) return null
        val root = runCatching { JSONObject(resp.body) }.getOrNull() ?: return null

        val user = root.optJSONObject("user")
        val screen = user?.optString("screen_name").orEmpty()
        val display = user?.optString("name").orEmpty()
        val text = root.optString("text").ifBlank { root.optString("full_text") }

        val items = mutableListOf<MediaItem>()
        val details = root.optJSONArray("mediaDetails") ?: JSONArray()
        for (i in 0 until details.length()) {
            val m = details.optJSONObject(i) ?: continue
            when (m.optString("type")) {
                "photo" -> {
                    val u = m.optString("media_url_https")
                    if (u.isNotBlank()) {
                        items += MediaItem(
                            "photo", u, mimeFor(u, "image/jpeg"),
                            fileName(screen, id, items.size, u, "jpg"),
                            thumbUrl = u,
                        )
                    }
                }
                "video", "animated_gif" -> {
                    val variants = m.optJSONObject("video_info")?.optJSONArray("variants")
                    val u = bestVariant(variants)
                    if (!u.isNullOrBlank()) {
                        // animated_gif 必须保留 gif 语义，否则会被当成普通视频存成 mp4
                        val kind = if (m.optString("type") == "animated_gif") "gif" else "video"
                        items += MediaItem(
                            kind, u, mimeFor(u, "video/mp4"),
                            fileName(screen, id, items.size, u, "mp4"),
                            thumbUrl = m.optString("thumbnail_image_url")
                                .ifBlank { m.optString("media_url_https") },
                        )
                    }
                }
            }
        }
        if (items.isEmpty()) return null
        return TweetMedia(id, screen, display, text, items, "syndication")
    }

    /** X 嵌入式接口的 token 算法（纯数学推导，无需鉴权）。 */
    private fun syndicationToken(id: String): String {
        val value = id.toDoubleOrNull()?.div(1e15)?.times(Math.PI) ?: return ""
        return doubleToBase36(value).replace(Regex("(0+|\\.)"), "")
    }

    private fun doubleToBase36(value: Double): String {
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        var intPart = value.toLong()
        var frac = value - intPart
        val head = StringBuilder()
        if (intPart == 0L) head.append('0') else {
            val tmp = StringBuilder()
            while (intPart > 0) {
                tmp.append(digits[(intPart % 36).toInt()])
                intPart /= 36
            }
            head.append(tmp.reverse())
        }
        if (frac <= 0.0) return head.toString()
        val sb = StringBuilder(head).append('.')
        var guard = 0
        while (frac > 0.0 && guard++ < 20) {
            frac *= 36
            val d = frac.toInt()
            sb.append(digits[d])
            frac -= d
        }
        return sb.toString()
    }

    // --------------------------------------------------------------- vxtwitter

    private fun fromVxTwitter(id: String): TweetMedia? {
        val resp = Http.get("https://api.vxtwitter.com/i/status/$id")
        if (resp.code != 200) return null
        val root = runCatching { JSONObject(resp.body) }.getOrNull() ?: return null
        val screen = root.optString("user_screen_name")
        val display = root.optString("user_name")
        val text = root.optString("text")

        val items = mutableListOf<MediaItem>()
        val arr = root.optJSONArray("media_extended") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val u = m.optString("url")
            if (u.isBlank()) continue
            val type = m.optString("type")
            val isImage = type == "image"
            val kind = when {
                isImage -> "photo"
                type == "gif" -> "gif"
                u.contains("/tweet_video/") -> "gif"
                else -> "video"
            }
            items += MediaItem(
                kind = kind,
                url = u,
                mime = mimeFor(u, if (isImage) "image/jpeg" else "video/mp4"),
                filename = fileName(screen, id, items.size, u, if (isImage) "jpg" else "mp4"),
                thumbUrl = if (isImage) u else m.optString("thumbnail_url"),
            )
        }
        if (items.isEmpty()) return null
        return TweetMedia(id, screen, display, text, items, "vxtwitter")
    }

    // -------------------------------------------------------------------- utils

    private fun bestVariant(variants: JSONArray?): String? {
        if (variants == null || variants.length() == 0) return null
        var best: String? = null
        var bestBitrate = -1
        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            val u = v.optString("url")
            if (u.isBlank() || u.contains(".m3u8")) continue
            val bitrate = v.optInt("bitrate", 0)
            if (bitrate > bestBitrate) {
                bestBitrate = bitrate
                best = u
            }
        }
        // 没有普通 mp4 时退回任意可下载直链（可能是 m3u8，下载层会做分段拼接）
        if (best == null) {
            for (i in 0 until variants.length()) {
                val u = variants.optJSONObject(i)?.optString("url").orEmpty()
                if (u.isNotBlank()) best = u
            }
        }
        return best
    }

    private fun mimeFor(url: String, fallback: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".mp4") -> "video/mp4"
            path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            else -> fallback
        }
    }

    private fun fileName(author: String, tweetId: String, index: Int, url: String, fallbackExt: String): String {
        val path = url.substringBefore('?')
        val raw = path.substringAfterLast('.', fallbackExt).lowercase()
        val ext = if (raw.length in 2..5 && raw.all { it.isLetterOrDigit() }) raw else fallbackExt
        val who = author.ifBlank { "unknown" }.replace(Regex("[^A-Za-z0-9_]"), "")
        return "@${who}_${tweetId}_${index + 1}.$ext"
    }
}
