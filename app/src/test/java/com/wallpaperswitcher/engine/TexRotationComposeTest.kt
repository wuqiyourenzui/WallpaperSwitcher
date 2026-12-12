package com.wallpaperswitcher.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TexRotation.compose] 的**合成顺序**契约。
 *
 * 真实 bug：设置里选"逆时针"，横屏视频补转后却像顺时针（差 180°），而同一方向的
 * 静态图片正常。根因是补转被乘在了 SurfaceTexture 矩阵的**右边**（纹理空间）：
 * 平台矩阵带 v 轴翻转时 `M⁻¹ R M = R⁻¹`，方向正好反过来。
 *
 * 这里用纯数学钉住：`compose(M, cw)` 必须满足 `M⁻¹ · compose(M,cw)(u) == R(u)`，
 * 也就是"屏幕上的 u 采样到的是图片的 R(u) 点"。
 */
class TexRotationComposeTest {

    /** 列主序 4x4 乘 2D 齐次点（补转/平台矩阵都不带透视，w 恒为 1）。 */
    private fun apply(m: FloatArray, u: Float, v: Float): FloatArray =
        floatArrayOf(
            m[0] * u + m[4] * v + m[12],
            m[1] * u + m[5] * v + m[13],
        )

    private fun applyPoint(m: FloatArray, p: FloatArray): FloatArray = apply(m, p[0], p[1])

    private fun assertPoint(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected[0], actual[0], 1e-4f)
        assertEquals(expected[1], actual[1], 1e-4f)
    }

    private val identity = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    /** SurfaceTexture 常见的"v 轴翻转"平台矩阵：T(u,v) = (u, 1-v)，自逆。 */
    private val flipV = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    private val corners = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.25f to 0.75f)

    @Test
    fun `compose with an identity platform is the plain turn`() {
        for (clockwise in listOf(true, false)) {
            val composed = TexRotation.compose(identity, clockwise)
            for ((u, v) in corners) {
                assertPoint(TexRotation.textureOf(clockwise, u, v), apply(composed, u, v))
            }
        }
    }

    @Test
    fun `compose applies the turn inside a flipped platform matrix`() {
        for (clockwise in listOf(true, false)) {
            val composed = TexRotation.compose(flipV, clockwise)
            for ((u, v) in corners) {
                // 屏幕点 u 采样到的纹理位置再经平台矩阵还原 = 图片的 R(u) 点。
                // 若顺序写反（R×M），这里得到的是 R⁻¹(u)，断言立刻失败。
                assertPoint(
                    TexRotation.textureOf(clockwise, u, v),
                    applyPoint(flipV, apply(composed, u, v)),
                )
            }
        }
    }

    @Test
    fun `counter clockwise sends the picture top edge to the screen left edge`() {
        // 用户在设置里选"逆时针"时，图片上边缘中点（0.5, 1）必须出现在
        // 屏幕左边缘中点（0, 0.5）。
        val composed = TexRotation.compose(flipV, false)
        assertPoint(floatArrayOf(0.5f, 1f), applyPoint(flipV, apply(composed, 0f, 0.5f)))
    }

    @Test
    fun `clockwise sends the picture top edge to the screen right edge`() {
        val composed = TexRotation.compose(flipV, true)
        assertPoint(floatArrayOf(0.5f, 1f), applyPoint(flipV, apply(composed, 1f, 0.5f)))
    }

    @Test
    fun `compose keeps the sample inside the unit square`() {
        for (platform in listOf(identity, flipV)) {
            for (clockwise in listOf(true, false)) {
                val composed = TexRotation.compose(platform, clockwise)
                for ((u, v) in corners) {
                    val p = apply(composed, u, v)
                    assertTrue("u out of range: ${p[0]}", p[0] in -1e-4f..1.0001f)
                    assertTrue("v out of range: ${p[1]}", p[1] in -1e-4f..1.0001f)
                }
            }
        }
    }

    @Test
    fun `compose does not mutate the platform matrix`() {
        val copy = flipV.copyOf()
        TexRotation.compose(flipV, false)
        assertArrayEquals(copy, flipV, 0f)
    }
}
