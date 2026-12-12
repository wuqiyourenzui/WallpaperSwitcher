package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.ScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用**这台机器的真实分辨率**（1200x2608，Redmi 25102RKBEC）把档位表打出来，
 * 顺便把几条"必须成立"的性质钉住。
 *
 * 打印的表格会进 test 报告（system-out），用来人眼核对"1080p 只应是轻度增强、
 * 480p 应当满档"这类判断，而不是靠猜。
 */
class EnhanceTuningDeviceTest {

    private val screenW = 1200f
    private val screenH = 2608f

    private data class Case(val label: String, val w: Float, val h: Float)

    private val cases = listOf(
        Case("360p 竖 360x640", 360f, 640f),
        Case("480p 竖 480x854", 480f, 854f),
        Case("720p 竖 720x1280", 720f, 1280f),
        Case("1080p 竖 1080x1920", 1080f, 1920f),
        Case("1080p 横 1920x1080", 1920f, 1080f),
        Case("1440p 竖 1440x2560", 1440f, 2560f),
        Case("4K 竖 2160x3840", 2160f, 3840f),
    )

    @Test
    fun `print the tuning table for this screen`() {
        println("=== 画质增强档位（屏幕 ${screenW.toInt()}x${screenH.toInt()}，FILL，清晰度增强=开）===")
        println(String.format("%-22s %8s %6s %8s %8s", "源", "放大倍数", "旁路", "enhance", "sharp"))
        cases.forEach { case ->
            val up = EnhanceTuning.upscaleFactor(case.w, case.h, screenW, screenH, ScaleMode.FILL)
            val p = EnhanceTuning.params(
                case.w, case.h, screenW, screenH, ScaleMode.FILL,
                enhancementEnabled = true, sharpnessScale = 1.5f,
            )
            println(
                String.format(
                    "%-22s %8.2fx %6s %8.3f %8.3f",
                    case.label, up, if (p.bypass) "是" else "否", p.enhancement, p.sharpness,
                ),
            )
        }
        println("=== FIT（信箱模式）===")
        cases.forEach { case ->
            val up = EnhanceTuning.upscaleFactor(case.w, case.h, screenW, screenH, ScaleMode.FIT)
            val p = EnhanceTuning.params(
                case.w, case.h, screenW, screenH, ScaleMode.FIT,
                enhancementEnabled = true, sharpnessScale = 1.5f,
            )
            println(
                String.format(
                    "%-22s %8.2fx %6s %8.3f %8.3f",
                    case.label, up, if (p.bypass) "是" else "否", p.enhancement, p.sharpness,
                ),
            )
        }
    }

    @Test
    fun `low resolution gets full strength and high resolution is left alone`() {
        fun fill(w: Float, h: Float) = EnhanceTuning.params(
            w, h, screenW, screenH, ScaleMode.FILL, true, 1.5f,
        )

        // 360p/480p：满档增强 + 抖动
        assertEquals(1f, fill(360f, 640f).enhancement, 0.001f)
        assertEquals(1f, fill(480f, 854f).enhancement, 0.001f)
        assertTrue(fill(480f, 854f).deband > 0f)

        // 720p：接近满档但还没到顶
        val p720 = fill(720f, 1280f)
        assertTrue(p720.enhancement > 0.85f && p720.enhancement < 1f)

        // 1080p 竖（约 1.36x）：轻到中档，但必须**看得出来**。
        // 老曲线给 5%（实测观感"只是变亮"），现在从 MIN_STRENGTH 起步。
        val p1080 = fill(1080f, 1920f)
        assertTrue(
            "1080p 档位 ${p1080.enhancement} 应落在轻到中档",
            p1080.enhancement >= EnhanceTuning.MIN_STRENGTH && p1080.enhancement < 0.7f,
        )

        // 1440p 竖：FILL 下高度只有 1.02x（等于 1:1）→ 不跑放大算法，只做 5-tap 锐化。
        // 旧版在 1.15 以下整体旁路，用户看到的就是"开关没区别"。
        val p1440 = fill(1440f, 2560f)
        assertFalse(p1440.bypass)
        assertEquals(0f, p1440.enhancement, 0f)
        assertTrue("1:1 也要有锐化", p1440.sharpness > 0f)

        // 4K 竖：显示时被缩小（两个方向都 < 1）→ 整体旁路
        assertTrue(fill(2160f, 3840f).bypass)
        assertTrue(fill(4000f, 6000f).bypass)
    }

    @Test
    fun `sharpness never exceeds the formula cap`() {
        // 上限 = 公式在最大 boost 时的值（底数 0.22 是本次调高后的取值）。
        val cap = 1.5f * (0.22f + 0.30f)
        listOf(360f to 640f, 480f to 854f, 720f to 1280f, 120f to 240f).forEach { (w, h) ->
            val p = EnhanceTuning.params(w, h, screenW, screenH, ScaleMode.FILL, true, 1.5f)
            assertTrue("$w x $h 超出上限: ${p.sharpness}", p.sharpness <= cap + 1e-4f)
        }
    }
}
