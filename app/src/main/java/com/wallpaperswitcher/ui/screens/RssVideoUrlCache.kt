package com.wallpaperswitcher.ui.screens

/**
 * 订阅源视频「解析出来的播放地址」的短期记忆。
 *
 * 为什么要它：视频页每次进来都要先跑一遍规则（`loadRssArticleContent` + `extractVideoUrl`），
 * 慢的源光这一步就是好几秒 —— 而同一个视频刚刚才解析过，地址几乎不会变（会变的是 CDN 的
 * 签名，通常几十分钟到几小时）。这里按文章 guid 记住上次解析到的地址与请求头：
 *
 *  - 再次打开同一个视频 → 立刻起播，不再等解析；
 *  - 一旦播放报错（签名过期）→ [invalidate]，退回「重新解析」那条老路。
 *
 * 只放在内存里，进程退出即失效：不做磁盘缓存，避免拿着过期地址反复失败。
 */
internal object RssVideoUrlCache {

    /** 缓存多久：签名一般能活更久，超过这个时间就重新解析一遍更稳。 */
    private const val TTL_MS = 10 * 60 * 1000L

    /** 最多记几个：一个会话里来回看的视频不会太多。 */
    private const val MAX_ENTRIES = 16

    class Entry(val url: String, val headers: Map<String, String>, val atMs: Long)

    private val map = LinkedHashMap<String, Entry>()

    @Synchronized
    fun get(key: String): Entry? {
        val hit = map[key] ?: return null
        if (System.currentTimeMillis() - hit.atMs > TTL_MS) {
            map.remove(key)
            return null
        }
        return hit
    }

    @Synchronized
    fun put(key: String, url: String, headers: Map<String, String>) {
        if (key.isBlank() || url.isBlank()) return
        map.remove(key)
        map[key] = Entry(url, headers, System.currentTimeMillis())
        while (map.size > MAX_ENTRIES) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
    }

    /** 播放失败时调用：地址多半过期了，下一次重新解析。 */
    @Synchronized
    fun invalidate(key: String) {
        map.remove(key)
    }
}
