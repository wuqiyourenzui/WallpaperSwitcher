package com.wallpaperswitcher.engine

/**
 * 下载进度相关的纯计算，抽出来是为了能单测（见 DownloadProgressTest）。
 *
 * 这些数字直接显示在「分组详情 → 添加壁纸下面」的进度条上，算错一位用户就会看到
 * 一条走不到头（或提前满格）的条子。
 */
internal object DownloadProgress {

    /** 默认的进度上报间隔：200ms 一次，120Hz 面板上也够顺滑，又不会白烧 CPU。 */
    const val REPORT_INTERVAL_MS = 200L

    /**
     * 该不该把这一次的字节进度报出去（节流）。
     *
     * 单独抽出来是因为第一版把"还没报过"表示成 `Long.MIN_VALUE` 再算差值 —— JVM 的
     * Long 运算会溢出成负数，条件永远不成立，于是整段下载**一次都不报**，进度条只在
     * 最后的收尾上报时从 0 直接跳到 100%（用户实测到的"条子不动、下完直接跳到结尾"）。
     * 现在"还没报过"用 `lastReportMs <= 0` 明确表达，时钟回退时也放行。
     */
    fun shouldReport(
        nowMs: Long,
        lastReportMs: Long,
        intervalMs: Long = REPORT_INTERVAL_MS,
    ): Boolean {
        if (lastReportMs <= 0L) return true
        if (nowMs < lastReportMs) return true
        return nowMs - lastReportMs >= intervalMs
    }

    /**
     * HLS 没有 `Content-Length`，总长度只能估：已下字节 ÷ 已下分片数 × 分片总数。
     *
     * 分片大小不会完全一致，这个估计会小幅度上下抖动 —— 传进来的 [previous] 是上一次
     * 报出去的值，函数取两者较大者，保证进度条**只涨不跌**（倒退的进度条比不准更难看，
     * 用户会以为下载出错了）。
     *
     * @return 估计总字节；[doneSegments] <= 0 或还没有字节时返回 [previous]。
     */
    fun hlsEstimatedTotal(
        doneBytes: Long,
        doneSegments: Int,
        totalSegments: Int,
        previous: Long = 0L,
    ): Long {
        if (doneSegments <= 0 || totalSegments <= 0) return previous
        val average = doneBytes / doneSegments
        if (average <= 0L) return previous
        return maxOf(previous, average * totalSegments)
    }

    /**
     * 进度条上显示的媒体名：优先 URL 的最后一段（视频常见 `xxx.mp4`，一眼认得），
     * 不像文件名（没有扩展名、太长、是空的）时退回文章标题。
     *
     * 纯字符串处理，不碰 `android.net.Uri`/`URLDecoder` 之外的东西 —— 这样单测不用设备。
     */
    fun mediaLabel(url: String, fallbackTitle: String): String {
        val raw = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val decoded = try {
            java.net.URLDecoder.decode(raw, "UTF-8")
        } catch (_: Throwable) {
            raw
        }
        val usable = decoded.isNotBlank() && decoded.length <= 60 && decoded.contains('.')
        return when {
            usable -> decoded
            fallbackTitle.isNotBlank() -> fallbackTitle
            else -> "video"
        }
    }
}
