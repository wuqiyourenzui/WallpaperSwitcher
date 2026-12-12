package com.wallpaperswitcher.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FrameStats] 是"滑动顺不顺"的判据，所以它的百分位必须是对的：
 * 统计口径错一位，就没法拿它判断优化有没有效果。
 *
 * 帧预算按 120Hz 面板取 8_333_333ns（每帧 8.3ms），和真机一致。
 */
class FrameStatsTest {

    private val budgetNs = 8_333_333L
    private fun ms(v: Int) = v * 1_000_000L

    @Test
    fun `empty window produces no summary`() {
        val stats = FrameStats(budgetNs)
        assertNull(stats.takeSummary())
        assertNull(stats.percentileMs(50))
    }

    @Test
    fun `steady full-rate frames are not jank`() {
        val stats = FrameStats(budgetNs)
        repeat(1000) { stats.record(ms(5)) }
        val line = stats.takeSummary()
        assertNotNull(line)
        assertTrue(line!!.contains("frames=1000"))
        assertTrue("no jank expected: $line", line.contains("jank=0.0%"))
        assertTrue(line.contains("p50=5ms"))
        assertTrue(line.contains("worst=5ms"))
    }

    @Test
    fun `jank counts a frame slower than the budget exactly once`() {
        val stats = FrameStats(budgetNs)
        // 9 帧在预算内、1 帧超预算、1 帧超两倍预算。
        repeat(9) { stats.record(ms(5)) }
        stats.record(ms(10))
        stats.record(ms(30))
        assertEquals(11, stats.frames)
        assertEquals(2, stats.jankFrames)   // 10ms 与 30ms 都超 8.3ms
        assertEquals(1, stats.jankFrames2x) // 只有 30ms 超 16.6ms
        assertEquals(ms(30), stats.worstNs)
        val line = stats.takeSummary()!!
        assertTrue(line.contains("jank=18.2%"))
        assertTrue(line.contains("jank2x=9.1%"))
        assertTrue(line.contains("worst=30ms"))
    }

    @Test
    fun `percentiles pick the expected bucket`() {
        val stats = FrameStats(budgetNs)
        repeat(90) { stats.record(ms(8)) }
        repeat(10) { stats.record(ms(20)) }
        assertEquals(8, stats.percentileMs(50))
        assertEquals(8, stats.percentileMs(90))
        // 第 99 百分位落在长帧那一档。
        assertEquals(20, stats.percentileMs(99))
        assertEquals(20, stats.percentileMs(100))
    }

    @Test
    fun `frames beyond the histogram cap land in the last bucket`() {
        val stats = FrameStats(budgetNs)
        stats.record(ms(5))
        stats.record(ms(FrameStats.MAX_BUCKET_MS + 500))
        val line = stats.takeSummary()!!
        assertTrue("long frame must be reported as capped: $line", line.contains("p99=>200ms"))
        assertTrue(line.contains("worst=700ms"))
    }

    @Test
    fun `summary resets the window so the next line covers only new frames`() {
        val stats = FrameStats(budgetNs)
        repeat(4) { stats.record(ms(5)) }
        assertNotNull(stats.takeSummary())
        assertEquals(0, stats.frames)
        assertNull("nothing new to report", stats.takeSummary())
        repeat(2) { stats.record(ms(5)) }
        assertTrue(stats.takeSummary()!!.contains("frames=2"))
    }

    @Test
    fun `non-positive samples are ignored`() {
        val stats = FrameStats(budgetNs)
        stats.record(0)
        stats.record(-5)
        assertEquals(0, stats.frames)
        assertNull(stats.takeSummary())
    }

    @Test
    fun `dropped samples are reported so a busy main thread cannot hide`() {
        val stats = FrameStats(budgetNs)
        stats.recordDropped(7)
        stats.record(ms(5))
        val line = stats.takeSummary()!!
        assertTrue("dropped must be visible in the summary: $line", line.contains("dropped=7"))
        // 窗口重置后丢帧计数也归零，下一行只反映新窗口。
        stats.record(ms(5))
        assertTrue(stats.takeSummary()!!.contains("dropped=0"))
    }
}
