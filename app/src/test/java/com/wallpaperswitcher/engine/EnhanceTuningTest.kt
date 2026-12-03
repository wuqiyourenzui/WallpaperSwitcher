package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.ScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画质增强的档位规则。用户报过"已经够清晰的图也被锐化出白边"、
 * "低清图放大后还是很平" —— 两条都钉在这里。
 */
class EnhanceTuningTest {

    private val screenW = 1200f
    private val screenH = 2608f

    private fun params(
        srcW: Float,
        srcH: Float,
        mode: ScaleMode = ScaleMode.FILL,
        enabled: Boolean = true,
        sharpScale: Float = 1.5f,
    ) = EnhanceTuning.params(srcW, srcH, screenW, screenH, mode, enabled, sharpScale)

    @Test
    fun `source at or above screen size is bypassed`() {
        // 1440p 竖图缩小显示：放大倍数 < 1，必须完全旁路。
        val p = params(1440f, 2880f)
        assertTrue(p.bypass)
        assertEquals(0f, p.sharpness, 0f)
        assertEquals(0f, p.enhancement, 0f)
        assertEquals(0f, p.deband, 0f)
    }

    @Test
    fun `at 1 to 1 the image is still enhanced`() {
        // 解码阶段已经按屏幕像素缩过一遍，所以照片上屏就是 1:1、纹理是软的。
        // 老版本在 1.15 以下整体旁路 → 这类图开开关等于没开（真机 A/B 两张
        // 截图逐像素一致）。现在 1:1 也要增强，只是用最低档位。
        val p = params(1200f, 2608f)
        assertFalse(p.bypass)
        // 不跑放大算法（跑了反而更软），只保留 5-tap 锐化
        assertEquals(0f, p.enhancement, 0f)
        assertEquals(
            1.5f * EnhanceTuning.NATIVE_SHARPNESS,
            p.sharpness,
            1e-4f,
        )
        // 1:1 不放大 → 没有"放大把 8bit 台阶拉长"的色带问题，所以不加抖动
        // （旁路时像素完全不动，这里不应偷偷加 1LSB 噪声）。
        assertEquals(0f, p.deband, 0f)
        // 经典分支现在会用 lumaOnlySharpen 只锐亮度，色度按这个比例回收。
        assertEquals(EnhanceTuning.CHROMA_KEEP_MAX, p.chromaKeep, 1e-6f)
    }

    @Test
    fun `shrunk on screen is still bypassed`() {
        // 显示时被缩小（尺度 < 1）：本来就不缺清晰度，别乱锐化。
        val p = params(1600f, 3200f)
        assertTrue(p.bypass)
    }

    @Test
    fun `480p source is fully enhanced and dithered`() {
        // 480x854 在 1200x2608 上约 3.05 倍：满档 + 抖动。
        val p = params(480f, 854f)
        assertFalse(p.bypass)
        assertEquals(1f, p.enhancement, 0.001f)
        assertTrue(p.sharpness > 0f)
        assertEquals(EnhanceTuning.DEBAND_AMPLITUDE, p.deband, 1e-6f)
    }

    @Test
    fun `720p and 1080p land in between`() {
        // 720p 竖屏（720x1280）约 2.04 倍，1080p（1080x1920）约 1.36 倍。
        val p720 = params(720f, 1280f)
        val p1080 = params(1080f, 1920f)
        assertFalse(p1080.bypass)
        assertTrue("1080p 也要有轻度增强", p1080.enhancement > 0f)
        assertTrue("720p 必须比 1080p 强", p720.enhancement > p1080.enhancement)
        assertTrue("720p 还没到满档", p720.enhancement < 1f)
    }

    @Test
    fun `enhancement rises with the magnification factor`() {
        val two = params(1200f / 2f, 2608f / 2f)
        val three = params(1200f / 3f, 2608f / 3f)
        assertFalse(two.bypass)
        assertTrue(
            "3x 的增强档位必须高于 2x：$two vs $three",
            three.enhancement > two.enhancement,
        )
        assertTrue(two.enhancement < 1f)      // 2x 不该已经拉满
        assertEquals(1f, three.enhancement, 0.001f)
    }

    @Test
    fun `sharpness grows with magnification but stays bounded`() {
        val mild = params(1200f / 1.3f, 2608f / 1.3f)
        val strong = params(1200f / 4f, 2608f / 4f)
        assertTrue(strong.sharpness > mild.sharpness)
        // 上限：给再大的放大倍数也不能无限锐化。
        val extreme = params(120f, 260f)
        assertTrue(extreme.sharpness <= 1.5f * (0.22f + 0.30f) + 1e-4f)
    }

    @Test
    fun `mild magnification is no longer almost nothing`() {
        // 用户报过"开了只是变亮、没变清楚"：3024x4032 的图解码成 1512x2016 后约
        // 1.29x，老曲线（纯 smoothstep）只给 5% 强度。现在从 MIN_STRENGTH 起步。
        val p = params(1512f, 2016f)
        assertFalse(p.bypass)
        assertTrue(
            "1.29x 必须有看得见的强度，实际 ${p.enhancement}",
            p.enhancement >= EnhanceTuning.MIN_STRENGTH,
        )
        assertTrue("锐化也要能看出来，实际 ${p.sharpness}", p.sharpness > 0.25f)
    }

    @Test
    fun `user switch off means everything off`() {
        val p = params(240f, 520f, enabled = false)
        assertTrue(p.bypass)
        assertEquals(0f, p.sharpness, 0f)
        assertEquals(0f, p.deband, 0f)
    }

    @Test
    fun `fit mode only counts the smaller axis`() {
        // 横向 4K：FIT 下不放大（只按短边贴到屏幕），应当旁路。
        val p = params(3840f, 2160f, mode = ScaleMode.FIT)
        assertTrue(EnhanceTuning.upscaleFactor(3840f, 2160f, screenW, screenH, ScaleMode.FIT) < 1f)
        assertTrue(p.bypass)
    }

    @Test
    fun `edge-directed and local-contrast follow the magnification ramp`() {
        // 旁路时两者都必须是 0（否则 1:1 的图会被"增强"出塑料感/涂抹感）。
        val bypass = params(1440f, 2880f)
        assertEquals(0f, bypass.edgeDirected, 0f)
        assertEquals(0f, bypass.localContrast, 0f)

        // 低清：两者都到位，且不超过各自上限。
        val low = params(480f, 854f)
        assertTrue(low.edgeDirected > 0f && low.edgeDirected <= EnhanceTuning.EDGE_DIRECTED_MAX)
        assertTrue(low.localContrast > 0f && low.localContrast <= EnhanceTuning.LOCAL_CONTRAST_MAX)

        // 随放大倍数单调上升。
        val mid = params(1080f, 1920f)
        assertTrue(low.edgeDirected > mid.edgeDirected)
        assertTrue(low.localContrast > mid.localContrast)
    }

    @Test
    fun `degenerate sizes never divide by zero`() {
        assertEquals(1f, EnhanceTuning.upscaleFactor(0f, 0f, screenW, screenH, ScaleMode.FILL), 0f)
        val p = params(0f, 0f)
        assertTrue(p.bypass)
    }

    @Test
    fun `sharpening tapers above three and a half times`() {
        // 2x：不加收敛（trim = 1）
        val at2x = EnhanceTuning.params(600f, 800f, 1200f, 1600f, ScaleMode.FILL, true, 1f)
        // 4x：EASU 已经把边缘恢复硬了，再线性加锐化只会出描边 → 打 0.85 折
        val at4x = EnhanceTuning.params(300f, 400f, 1200f, 1600f, ScaleMode.FILL, true, 1f)
        val sharpPerBoost2x = at2x.sharpness / (0.13f + (2f - 1f) * 0.10f)
        val sharpPerBoost4x = at4x.sharpness / (0.13f + 3f * 0.10f)
        assertTrue(
            "4x 的每档锐化应低于 2x：$sharpPerBoost4x vs $sharpPerBoost2x",
            sharpPerBoost4x < sharpPerBoost2x,
        )
    }

    @Test
    fun `halo guard follows the enhancement ramp`() {
        // 源图比屏大（显示时被缩小）→ 旁路，边缘门控自然是 0
        val off = EnhanceTuning.params(1600f, 2133f, 1200f, 1600f, ScaleMode.FILL, true, 1f)
        assertEquals(0f, off.haloGuard, 0.0001f)
        val full = EnhanceTuning.params(400f, 533f, 1200f, 1600f, ScaleMode.FILL, true, 1f)
        assertTrue("满档应打开边缘门控", full.haloGuard > 0.5f)
        assertEquals(0f, EnhanceTuning.Params.OFF.haloGuard, 0.0001f)
    }

    @Test
    fun `rotated source swaps axes before comparing to the screen`() {
        // 1000x500 横图转 90° 竖放：源的宽对应屏幕的高。不换轴时 FIT 会算出
        // 1.2x（只给约 40% 强度），换轴后是真实的 2.4x（满档）—— 修掉的就是
        // 这个"旋转素材增强给不足"。
        val rotated = EnhanceTuning.params(
            1000f, 500f, screenW, screenH, ScaleMode.FIT, true, 1.5f,
            sourceAxesSwapped = true,
        )
        val swapped = params(500f, 1000f, mode = ScaleMode.FIT)
        assertFalse(rotated.bypass)
        assertEquals(swapped.enhancement, rotated.enhancement, 1e-6f)
        assertEquals(swapped.sharpness, rotated.sharpness, 1e-6f)
        assertEquals(1f, rotated.enhancement, 0.01f)
        val unswapped = params(1000f, 500f, mode = ScaleMode.FIT)
        assertTrue("不换轴会明显低估强度", unswapped.enhancement < rotated.enhancement)
    }

    @Test
    fun `rotated fill mode stops over-sharpening`() {
        // FILL 取较大轴：不换轴是 5.2x（锐化按满倍率加码、出描边），换轴后才是
        // 真实的 2.6x。
        val rotated = EnhanceTuning.params(
            1000f, 500f, screenW, screenH, ScaleMode.FILL, true, 1.5f,
            sourceAxesSwapped = true,
        )
        val swapped = params(500f, 1000f)
        assertEquals(swapped.enhancement, rotated.enhancement, 1e-6f)
        assertEquals(swapped.sharpness, rotated.sharpness, 1e-6f)
        val unswapped = params(1000f, 500f)
        assertTrue("不换轴会过锐", unswapped.sharpness > rotated.sharpness)
    }
}
