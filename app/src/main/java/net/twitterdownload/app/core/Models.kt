package net.twitterdownload.app.core

/** 一个可下载的媒体文件。 */
data class MediaItem(
    val kind: String,      // photo / video / gif
    val url: String,       // 首选直链（视频取最高码率 mp4）
    val mime: String,      // image/jpeg | video/mp4
    val filename: String,
    val thumbUrl: String = "", // 封面图（视频首帧 / 图片本身），用于解析页与未完成任务的缩略图
)

/** 一条推文解析结果。 */
data class TweetMedia(
    val tweetId: String,
    val author: String,
    val authorName: String,
    val text: String,
    val items: List<MediaItem>,
    val resolver: String,   // 命中的解析源：fxtwitter / syndication / vxtwitter
) {
    val mediaCount: Int get() = items.size
}

/** 下载任务（传给前台服务）。 */
data class DownloadTask(
    val url: String,
    val filename: String,
    val mime: String,
    val tweetId: String,
    val group: String,
    val thumbUrl: String = "",
    /** X 的 animated_gif 源文件是无音轨 mp4，需要本地转码成真正的 GIF */
    val isGif: Boolean = false,
)
