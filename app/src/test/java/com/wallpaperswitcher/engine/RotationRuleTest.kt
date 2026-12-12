package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 方向错位自动补转的判定规则（`quarterTurnFor`）。
 *
 * 这是"横屏图在竖屏桌面上要按设置转 90°"的唯一判据。真机上出现过
 * "应用在前台时定时切到的横屏图没转、回到桌面也没转"：判据本身没错，
 * 是喂给它的屏幕尺寸错了（取到了应用窗口的横屏尺寸）。这里把规则的语义
 * 钉死，避免以后再拿错误的输入去猜结果。
 */
class RotationRuleTest {

    /** 竖屏手机。 */
    private val screenW = 1200
    private val screenH = 2608

    @Test
    fun `landscape photo on a portrait screen turns counter clockwise`() {
        assertEquals(
            false,
            BitmapUtils.quarterTurnFor(2608, 1565, screenW, screenH, true, false)
        )
    }

    @Test
    fun `landscape photo on a portrait screen turns clockwise when asked`() {
        assertEquals(
            true,
            BitmapUtils.quarterTurnFor(2608, 1565, screenW, screenH, true, true)
        )
    }

    @Test
    fun `portrait photo on a portrait screen is left alone`() {
        assertNull(BitmapUtils.quarterTurnFor(1375, 2608, screenW, screenH, true, false))
    }

    @Test
    fun `landscape photo is left alone on a landscape screen`() {
        assertNull(BitmapUtils.quarterTurnFor(2608, 1565, 2608, 1200, true, false))
    }

    @Test
    fun `portrait photo turns on a landscape screen`() {
        assertEquals(
            false,
            BitmapUtils.quarterTurnFor(1375, 2608, 2608, 1200, true, false)
        )
    }

    @Test
    fun `square media never turns`() {
        assertNull(BitmapUtils.quarterTurnFor(2000, 2000, screenW, screenH, true, false))
    }

    @Test
    fun `feature off never turns`() {
        assertNull(BitmapUtils.quarterTurnFor(2608, 1565, screenW, screenH, false, false))
    }
}
