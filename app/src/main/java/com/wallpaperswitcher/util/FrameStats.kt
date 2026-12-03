package com.wallpaperswitcher.util

/**
 * 帧耗时统计（纯逻辑，无 Android 依赖，便于单测）。
 *
 * [record] 记录一帧的**总耗时**（`FrameMetrics.TOTAL_DURATION`），[takeSummary]
 * 输出一段汇总并清空窗口。直方图按整数毫秒分桶（上限 [MAX_BUCKET_MS]，更长的帧
 * 记进末桶），因此统计本身不分配、不排序，代价是毫秒级精度 —— 对"是不是掉帧"
 * 这个问题足够了（120Hz 面板的预算是 8.3ms）。
 */
internal class FrameStats(
    /** 一帧的时间预算，纳秒：超过它就是掉帧（jank）。 */
    private val budgetNs: Long,
) {

    private val histogram = IntArray(MAX_BUCKET_MS + 1)

    /** 格式化固定用 C 区域：`%.1f` 在逗号小数点的区域会写出 "0,6%"。 */
    private fun pct(numerator: Int, total: Int): String =
        String.format(java.util.Locale.US, "%.1f", 100.0 * numerator / total)

    var frames: Int = 0
        private set
    var jankFrames: Int = 0
        private set
    /** 超过两倍预算的帧：用户能明确感觉到"卡了一下"。 */
    var jankFrames2x: Int = 0
        private set
    var worstNs: Long = 0L
        private set

    /**
     * 系统因为回调排队太长而丢掉的样本数（`droppedCountSinceLastInvocation`）。
     *
     * 这个数必须报出来：主线程越忙、丢得越多 —— 也就是说**最卡的帧最容易被漏掉**。
     * 看到 dropped 明显大于 0 时，jank 百分比是偏乐观的下界。
     */
    var dropped: Int = 0
        private set

    fun record(totalNs: Long) {
        if (totalNs <= 0L) return
        frames++
        if (totalNs > budgetNs) jankFrames++
        if (totalNs > budgetNs * 2) jankFrames2x++
        if (totalNs > worstNs) worstNs = totalNs
        histogram[(totalNs / 1_000_000L).toInt().coerceIn(0, MAX_BUCKET_MS)]++
    }

    fun recordDropped(count: Int) {
        if (count > 0) dropped += count
    }

    /** 第 [p] 百分位的帧耗时（毫秒）；窗口内没有帧时返回 null。 */
    fun percentileMs(p: Int): Int? {
        if (frames == 0) return null
        val target = (frames.toLong() * p.coerceIn(1, 100) + 99L) / 100L
        var seen = 0L
        for (ms in histogram.indices) {
            val n = histogram[ms]
            if (n == 0) continue
            seen += n
            if (seen >= target) return ms
        }
        return MAX_BUCKET_MS
    }

    /**
     * 输出一行汇总并清空窗口；窗口内没有帧时返回 null（静止时不打印）。
     *
     * 形如 `frames=1240 budget=8.3ms jank=0.6% jank2x=0.1% p50=8ms p90=9ms p99=17ms worst=31ms dropped=0`。
     */
    fun takeSummary(): String? {
        if (frames == 0) return null
        val total = frames
        fun fmt(p: Int): String = when (val ms = percentileMs(p)) {
            null -> "-"
            MAX_BUCKET_MS -> ">${MAX_BUCKET_MS}ms"
            else -> "${ms}ms"
        }
        val line = "frames=$total budget=${String.format(java.util.Locale.US, "%.1f", budgetNs / 1e6)}ms" +
            " jank=${pct(jankFrames, total)}%" +
            " jank2x=${pct(jankFrames2x, total)}%" +
            " p50=${fmt(50)} p90=${fmt(90)} p99=${fmt(99)}" +
            " worst=${worstNs / 1_000_000}ms" +
            " dropped=$dropped"
        reset()
        return line
    }

    fun reset() {
        frames = 0
        jankFrames = 0
        jankFrames2x = 0
        worstNs = 0L
        dropped = 0
        histogram.fill(0)
    }

    companion object {
        /** 直方图上界（毫秒）。超过这个值的帧一律计入末桶。 */
        const val MAX_BUCKET_MS = 200
    }
}
