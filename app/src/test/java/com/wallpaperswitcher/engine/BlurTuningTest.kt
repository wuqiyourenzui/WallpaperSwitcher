package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 柔化强度的换算必须可预测。
 *
 * 真机上踩过的坑都是边界：强度存成 0 却还在采样（多花 8 次纹理采样）、
 * 存成 101 之后半径溢出（方形伪影）、压暗开关关着但仍压暗（画面莫名变暗）。
 * 重模糊这一档还要钉住"什么时候必须换两遍分离高斯"。
 */
class BlurTuningTest {

    @Test
    fun `zero strength means no blur at all`() {
        assertEquals(0f, BlurTuning.radiusPx(0), 0.0001f)
        assertFalse(BlurTuning.isActive(0))
    }

    @Test
    fun `full strength reaches the background blur ceiling`() {
        assertEquals(BlurTuning.MAX_RADIUS_PX, BlurTuning.radiusPx(BlurTuning.MAX_STRENGTH), 0.0001f)
        assertEquals(60f, BlurTuning.MAX_RADIUS_PX, 0.0001f)
        assertTrue(BlurTuning.isActive(BlurTuning.MAX_STRENGTH))
    }

    @Test
    fun `radius follows the squared curve`() {
        // 平方曲线：中点只给 1/4 的半径 —— 前半段留给"柔化"，后半段才是虚化。
        // 上限 60px（用户要求"再糊一点"后从 40px 提高）。
        assertEquals(15f, BlurTuning.radiusPx(50), 0.0001f)
        assertEquals(3.75f, BlurTuning.radiusPx(25), 0.0001f)
        assertEquals(33.75f, BlurTuning.radiusPx(75), 0.0001f)
    }

    @Test
    fun `out of range strength is clamped instead of throwing`() {
        assertEquals(0f, BlurTuning.radiusPx(-40), 0.0001f)
        assertEquals(BlurTuning.MAX_RADIUS_PX, BlurTuning.radiusPx(400), 0.0001f)
        assertFalse(BlurTuning.isActive(-1))
    }

    @Test
    fun `two pass kicks in only above the single pass limit`() {
        assertFalse(BlurTuning.needsTwoPass(0f))
        assertFalse(BlurTuning.needsTwoPass(BlurTuning.LIGHT_RADIUS_PX))
        assertTrue(BlurTuning.needsTwoPass(BlurTuning.LIGHT_RADIUS_PX + 0.5f))
        assertTrue(BlurTuning.needsTwoPass(BlurTuning.MAX_RADIUS_PX))
    }
}
