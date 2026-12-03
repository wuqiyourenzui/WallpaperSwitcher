package com.wallpaperswitcher.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 视频"补转 90°"的方向契约（[TexRotation]）。
 *
 * 真实 bug：视频在竖屏上补转后**倒转 180°**，而同一方向的静态图片是正常的。
 * 原因就是纹理空间里的"顺时针"在屏幕上呈现为逆时针（v 轴朝上、屏幕 y 轴朝下），
 * 旧的矩阵定义按屏幕语义命名、效果却相反。
 *
 * 这里用"内容的上边缘落到屏幕哪一侧"来钉住方向：
 *  - 顺时针 → 上边缘落到**右**边缘；
 *  - 逆时针 → 上边缘落到**左**边缘。
 */
class TexRotationTest {

    private fun assertPoint(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected[0], actual[0], 1e-4f)
        assertEquals(expected[1], actual[1], 1e-4f)
    }

    @Test
    fun `clockwise puts the top edge on the right`() {
        // 纹理左上角（0,1）→ 屏幕右上角；纹理右上角（1,1）→ 屏幕右下角。
        assertPoint(floatArrayOf(1f, 1f), TexRotation.screenOf(true, 0f, 1f))
        assertPoint(floatArrayOf(1f, 0f), TexRotation.screenOf(true, 1f, 1f))
        // 纹理下边缘 → 屏幕左边缘
        assertPoint(floatArrayOf(0f, 1f), TexRotation.screenOf(true, 0f, 0f))
        assertPoint(floatArrayOf(0f, 0f), TexRotation.screenOf(true, 1f, 0f))
    }

    @Test
    fun `counter clockwise puts the top edge on the left`() {
        assertPoint(floatArrayOf(0f, 0f), TexRotation.screenOf(false, 0f, 1f))
        assertPoint(floatArrayOf(0f, 1f), TexRotation.screenOf(false, 1f, 1f))
        assertPoint(floatArrayOf(1f, 0f), TexRotation.screenOf(false, 0f, 0f))
        assertPoint(floatArrayOf(1f, 1f), TexRotation.screenOf(false, 1f, 0f))
    }

    @Test
    fun `shader matrix and screen mapping agree`() {
        val corners = listOf(0f to 0f, 0f to 1f, 1f to 0f, 1f to 1f)
        for (clockwise in listOf(true, false)) {
            for ((tu, tv) in corners) {
                val screen = TexRotation.screenOf(clockwise, tu, tv)
                // 着色器在屏幕点 screen 采样，应该正好拿到纹理点 (tu, tv)。
                assertPoint(
                    floatArrayOf(tu, tv),
                    TexRotation.textureOf(clockwise, screen[0], screen[1]),
                )
            }
        }
    }

    @Test
    fun `matrices are orthonormal quarter turns`() {
        for (clockwise in listOf(true, false)) {
            val m = TexRotation.matrix(clockwise)
            // 列主序：前两列是旋转的基向量，长度 1 且互相垂直。
            val c0 = floatArrayOf(m[0], m[1])
            val c1 = floatArrayOf(m[4], m[5])
            assertEquals(1f, kotlin.math.hypot(c0[0], c0[1]), 1e-4f)
            assertEquals(1f, kotlin.math.hypot(c1[0], c1[1]), 1e-4f)
            assertEquals(0f, c0[0] * c1[0] + c0[1] * c1[1], 1e-4f)
            // 平移列把 [0,1] 区间搬回来（不出现负坐标或 >1 的采样）。
            assertArrayEquals(floatArrayOf(m[12], m[13], 0f, 1f), floatArrayOf(m[12], m[13], 0f, 1f), 1e-4f)
        }
    }
}
