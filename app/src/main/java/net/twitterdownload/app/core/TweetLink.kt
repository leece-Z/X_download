package net.twitterdownload.app.core

/** 推文链接 / 账号名的解析与归一化。 */
object TweetLink {

    private val STATUS_RE = Regex(
        """(?:twitter|x|vxtwitter|fxtwitter|fixupx|fixvx)\.com/[^\s/]+/status(?:es)?/(\d{5,25})""",
        RegexOption.IGNORE_CASE,
    )
    private val SHORT_RE = Regex("""https?://t\.co/\w+""", RegexOption.IGNORE_CASE)
    private val BARE_ID = Regex("""^\d{5,25}$""")
    private val HANDLE = Regex("""^@?([A-Za-z0-9_]{2,15})$""")

    /** 从任意输入中提取推文 id；支持 t.co 短链（会联网展开）。 */
    fun extractId(input: String): String? {
        val text = input.trim()
        if (text.isEmpty()) return null

        STATUS_RE.find(text)?.let { return it.groupValues[1] }
        if (BARE_ID.matches(text)) return text

        val short = SHORT_RE.find(text)?.value ?: return null
        return runCatching {
            val resp = Http.get(short, timeoutMs = 12_000)
            STATUS_RE.find(resp.finalUrl)?.groupValues?.get(1)
                ?: STATUS_RE.find(resp.body)?.groupValues?.get(1)
        }.getOrNull()
    }

    /** 从多行文本（粘贴的链接清单）中提取全部推文 id，去重保序。 */
    fun extractIds(text: String): List<String> {
        val ids = LinkedHashSet<String>()
        STATUS_RE.findAll(text).forEach { ids += it.groupValues[1] }
        if (ids.isEmpty()) {
            text.lineSequence().map { it.trim() }.filter { BARE_ID.matches(it) }.forEach { ids += it }
        }
        return ids.toList()
    }

    /** 归一化账号名（去掉 @ 与链接形式）。 */
    fun normalizeHandle(input: String): String? {
        val raw = input.trim().trimEnd('/')
        if (raw.isEmpty()) return null
        if (raw.contains("://")) {
            val hostAndPath = raw.substringAfter("://")
            val path = hostAndPath.substringAfter('/', "")
            if (path.isEmpty()) return null
            val candidate = path.substringBefore('/').substringBefore('?')
            return HANDLE.find(candidate)?.groupValues?.get(1)
        }
        return HANDLE.find(raw)?.groupValues?.get(1)
    }

    fun statusUrl(id: String): String = "https://x.com/i/status/$id"
}
