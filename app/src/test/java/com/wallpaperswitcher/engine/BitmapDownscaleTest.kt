package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多步降采样的中间尺寸。这条规则决定了"大图缩到屏幕尺寸"之后边缘是不是干净：
 * 一步缩太多（>2x）会丢高频、出锯齿，必须逐级折半。
 */
class BitmapDownscaleTest {

    @Test
    fun `four megapixel photo halves down to the screen width`() {
        // 3024 → 1200：3024→1512→756 会小于 1200，所以路径是 1512、1200
        assertEquals(listOf(1512, 1200), BitmapUtils.downscaleWidths(3024, 1200))
    }

    @Test
    fun `every step is at most two times`() {
        val widths = BitmapUtils.downscaleWidths(6000, 1000)
        var prev = 6000
        for (w in widths) {
            assertTrue("单步超过 2x: $prev → $w", prev <= w * 2)
            assertTrue("尺寸必须递减: $prev → $w", w < prev)
            prev = w
        }
        assertEquals(1000, widths.last())
    }

    @Test
    fun `already small enough needs no scaling`() {
        assertTrue(BitmapUtils.downscaleWidths(1200, 1200).isEmpty())
        assertTrue(BitmapUtils.downscaleWidths(800, 1200).isEmpty())
        assertTrue(BitmapUtils.downscaleWidths(0, 1200).isEmpty())
    }

    @Test
    fun `mild downscale is a single exact step`() {
        // 1400 → 1200 只需一步（比例 1.17，不值得折半）
        assertEquals(listOf(1200), BitmapUtils.downscaleWidths(1400, 1200))
    }
}
