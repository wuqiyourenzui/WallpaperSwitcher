package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 这两个函数直接决定「分组详情」那条下载进度条的读数，所以把边界钉在这里：
 * 前进过的条子不能退回 0，走完的条子不能停在一半。
 */
class DownloadProgressTest {

    // --- HLS 总长度估计 -------------------------------------------------------

    @Test
    fun `hls estimate is zero until the first segment lands`() {
        assertEquals(0L, DownloadProgress.hlsEstimatedTotal(0L, 0, 100))
        assertEquals(0L, DownloadProgress.hlsEstimatedTotal(1024L, 0, 100))
        assertEquals(0L, DownloadProgress.hlsEstimatedTotal(1024L, 1, 0))
    }

    @Test
    fun `hls estimate uses the average segment size`() {
        // 1 段 512KB、共 10 段 → 估计 5MB。
        val half = DownloadProgress.hlsEstimatedTotal(512L * 1024, 1, 10)
        assertEquals(5L * 1024 * 1024, half)
    }

    @Test
    fun `hls estimate never shrinks as segments complete`() {
        // 分片大小不一致（真实 HLS 就是这样）：把上一次的值传回去，估计值必须单调不减，
        // 进度条不会出现"往回退"的观感。
        var previous = 0L
        val segmentSizes = longArrayOf(100, 120, 90, 110, 105, 95, 100, 130)
        var downloaded = 0L
        segmentSizes.forEachIndexed { index, size ->
            downloaded += size
            val estimate = DownloadProgress.hlsEstimatedTotal(
                downloaded, index + 1, segmentSizes.size, previous,
            )
            assertTrue(
                "estimate must be >= downloaded bytes at segment $index",
                estimate >= downloaded,
            )
            assertTrue(
                "estimate must not go backwards at segment $index ($estimate < $previous)",
                estimate >= previous,
            )
            previous = estimate
        }
    }

    @Test
    fun `hls estimate keeps the previous value when nothing is known yet`() {
        assertEquals(4096L, DownloadProgress.hlsEstimatedTotal(0L, 0, 10, 4096L))
        assertEquals(4096L, DownloadProgress.hlsEstimatedTotal(2048L, 0, 10, 4096L))
    }

    @Test
    fun `hls estimate reaches the real total when all segments are done`() {
        var downloaded = 0L
        val sizes = longArrayOf(1000, 2000, 1500)
        sizes.forEach { downloaded += it }
        assertEquals(
            downloaded,
            DownloadProgress.hlsEstimatedTotal(downloaded, sizes.size, sizes.size),
        )
    }

    // --- 上报节流 -------------------------------------------------------------

    @Test
    fun `throttle reports the very first sample`() {
        // 这是上一版真正的 bug：把"还没报过"表示成 Long.MIN_VALUE，now - MIN_VALUE
        // 在 JVM 上溢出成负数 → 条件永远不成立 → 整段下载一次都不报，
        // 进度条只在收尾上报时从 0 跳到 100%。
        assertTrue(DownloadProgress.shouldReport(nowMs = 123_456L, lastReportMs = 0L))
        assertTrue(
            "Long.MIN_VALUE 也不能把第一次上报堵住",
            DownloadProgress.shouldReport(nowMs = 123_456L, lastReportMs = Long.MIN_VALUE),
        )
    }

    @Test
    fun `throttle drops samples inside the interval`() {
        assertFalse(DownloadProgress.shouldReport(nowMs = 1_050L, lastReportMs = 1_000L))
        assertFalse(DownloadProgress.shouldReport(nowMs = 1_199L, lastReportMs = 1_000L))
    }

    @Test
    fun `throttle lets a sample through once the interval elapsed`() {
        assertTrue(DownloadProgress.shouldReport(nowMs = 1_200L, lastReportMs = 1_000L))
        assertTrue(DownloadProgress.shouldReport(nowMs = 5_000L, lastReportMs = 1_000L))
    }

    @Test
    fun `throttle tolerates a clock that goes backwards`() {
        // elapsedRealtime 正常单调，但设备休眠/时钟源切换时不该把进度永久卡死。
        assertTrue(DownloadProgress.shouldReport(nowMs = 10L, lastReportMs = 1_000L))
    }

    // --- 进度条上的名字 -------------------------------------------------------

    @Test
    fun `label prefers the file name from the url`() {
        assertEquals(
            "clip.mp4",
            DownloadProgress.mediaLabel("https://cdn.example.com/a/b/clip.mp4?sig=abc", "某篇文章"),
        )
    }

    @Test
    fun `label decodes percent-escaped names`() {
        assertEquals(
            "视频 01.mp4",
            DownloadProgress.mediaLabel(
                "https://cdn.example.com/%E8%A7%86%E9%A2%91%2001.mp4", "标题",
            ),
        )
    }

    @Test
    fun `label falls back to the article title when the url has no file name`() {
        assertEquals(
            "某篇文章",
            DownloadProgress.mediaLabel("https://cdn.example.com/play/index", "某篇文章"),
        )
    }

    @Test
    fun `label never returns an absurdly long name`() {
        val longName = "x".repeat(80) + ".mp4"
        assertEquals(
            "短标题",
            DownloadProgress.mediaLabel("https://cdn.example.com/$longName", "短标题"),
        )
    }

    @Test
    fun `label has a last-resort placeholder`() {
        assertEquals("video", DownloadProgress.mediaLabel("", ""))
    }
}
