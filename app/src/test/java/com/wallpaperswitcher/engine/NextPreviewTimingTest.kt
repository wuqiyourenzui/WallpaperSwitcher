package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.WallpaperGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「下一张预览」要按**切换真正发生的时刻**算候选分组。
 *
 * 真实 bug：两个分组设了不同时段，到点后定时切换切的是另一组的图，而首页预览
 * 还算着原来的组（预览按"打开首页的此刻"取启用分组，切换按"到点的时刻"取）。
 * [NextPreviewTiming.pickAt] 把那一刻算出来，预览与切换用同一个时间点。
 */
class NextPreviewTimingTest {

    @Test
    fun `pick time is the next scheduled tick`() {
        val now = 1_000_000L
        assertEquals(now + 30_000L, NextPreviewTiming.pickAt(now, 60_000L, now - 30_000L))
    }

    @Test
    fun `an overdue tick picks now`() {
        val now = 1_000_000L
        assertEquals(now, NextPreviewTiming.pickAt(now, 60_000L, now - 120_000L))
    }

    @Test
    fun `sequential plan wait wins over the screen clock`() {
        // 分组自带间隔时，顺序模式下这一跳的等待由 GroupSchedulePlan 给出。
        val now = 5_000L
        assertEquals(now + 7_000L, NextPreviewTiming.pickAt(now, 60_000L, now, planWaitMs = 7_000L))
    }

    @Test
    fun `a group whose window ends before the tick is not a candidate then`() {
        // A: 08:00-20:00，B: 20:00-08:00（跨午夜）。
        val a = WallpaperGroup(name = "A", activeFromMinute = 8 * 60, activeToMinute = 20 * 60)
        val b = WallpaperGroup(name = "B", activeFromMinute = 20 * 60, activeToMinute = 8 * 60)
        // 现在 19:59:30，下一跳 20:00:00 —— 那一刻 A 已经结束、B 才刚刚开始。
        val now = wallClockAt(19, 59, 30)
        val pickAt = NextPreviewTiming.pickAt(now, 60_000L, now - 30_000L)
        assertTrue("A 现在应当有效", GroupRules.isActiveAt(a, now))
        assertFalse("到点时 A 已经出了时段", GroupRules.isActiveAt(a, pickAt))
        assertTrue("到点时该轮到 B", GroupRules.isActiveAt(b, pickAt))
    }

    private fun wallClockAt(hour: Int, minute: Int, second: Int): Long =
        java.time.LocalDate.now()
            .atTime(hour, minute, second)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
}
