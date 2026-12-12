package com.wallpaperswitcher.wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 着色器是字符串常量，写错只会在真机上表现为"壁纸黑屏"，编译器一点忙都帮不上。
 * 这里把几条硬规则钉住（改 shader 时先跑它）：
 *  - 增强版着色器里 `uDeband` 必须在 `applyDeband` **之前**声明（GLSL 不允许先用后声明）；
 *  - 每一处 `gl_FragColor = ...` 都要经过 `applyDeband`（否则那条分支的色带抑制会漏掉）；
 *  - 回退着色器（编译失败时用）**不能**引用 `applyDeband`（它没有这个 uniform/函数）；
 *  - 老色值写法（未包 `applyDeband`）不应残留。
 */
class ShaderDebandTest {

    private val image = GlShaders.IMAGE_FRAGMENT_SHADER
    private val video = GlShaders.VIDEO_FRAGMENT_SHADER
    private val imageFallback = GlShaders.IMAGE_FRAGMENT_SHADER_FALLBACK
    private val videoFallback = GlShaders.VIDEO_FRAGMENT_SHADER_FALLBACK

    @Test
    fun `deband uniform is declared before the helper in both shaders`() {
        listOf("image" to image, "video" to video).forEach { (name, src) ->
            val uniformAt = src.indexOf("uniform float uDeband;")
            val helperAt = src.indexOf("vec4 applyDeband(")
            assertTrue("$name: 缺少 uDeband 声明", uniformAt >= 0)
            assertTrue("$name: 缺少 applyDeband", helperAt >= 0)
            assertTrue("$name: uDeband 必须先于 applyDeband 声明", uniformAt < helperAt)
            assertEquals("$name: uDeband 只声明一次", 1, countOf(src, "uniform float uDeband;"))
        }
    }

    @Test
    fun `every color write goes through applyDeband`() {
        listOf("image" to image, "video" to video).forEach { (name, src) ->
            val writes = countOf(src, "gl_FragColor =")
            val wrapped = countOf(src, "gl_FragColor = applyDeband(")
            assertEquals("$name: 有未包 applyDeband 的 gl_FragColor 写入", writes, wrapped)
        }
    }

    @Test
    fun `fallback shaders never reference the deband helper`() {
        listOf("image-fallback" to imageFallback, "video-fallback" to videoFallback).forEach {
            (name, src) ->
            assertEquals("$name: 回退着色器没有 uDeband/applyDeband", 0, countOf(src, "applyDeband"))
            assertEquals("$name: 回退着色器没有 uDeband", 0, countOf(src, "uDeband"))
            assertTrue("$name: 回退着色器仍要写颜色", countOf(src, "gl_FragColor =") > 0)
        }
    }

    @Test
    fun `helper is a no-op when the amplitude is zero`() {
        // 只是把"uDeband <= 0 直接返回"这条保证写在测试里：着色器没有单元测试，
        // 这行文本就是它的契约（改这一行要同时改这里的期望）。
        listOf(image, video).forEach { src ->
            assertTrue(src.contains("if (uDeband <= 0.0) return c;"))
        }
    }

    @Test
    fun `chroma-keep uniform is declared before the luma helper`() {
        listOf("image" to image, "video" to video).forEach { (name, src) ->
            val uniformAt = src.indexOf("uniform float uChromaKeep;")
            val helperAt = src.indexOf("vec4 lumaOnlySharpen(")
            assertTrue("$name: 缺少 uChromaKeep", uniformAt >= 0)
            assertTrue("$name: 缺少 lumaOnlySharpen", helperAt >= 0)
            assertTrue("$name: uChromaKeep 必须先声明", uniformAt < helperAt)
            assertEquals("$name: uChromaKeep 只声明一次", 1, countOf(src, "uniform float uChromaKeep;"))
        }
    }

    @Test
    fun `every sharpened write goes through the luma helper`() {
        // 三处"锐化后写出"都必须经过 lumaOnlySharpen（1:1 经典分支也算一处），
        // 否则那条路径仍会有彩边。
        // 1 处定义 + 3 处调用（RCAS、增强 unsharp、1:1 经典分支）。
        assertEquals(4, countOf(image, "lumaOnlySharpen("))
        assertEquals(4, countOf(video, "lumaOnlySharpen("))
        // 助手自身定义各一次（上面的计数里已含定义行，所以实际是 1 定义 + 1 调用/处）。
        assertEquals(1, countOf(image, "vec4 lumaOnlySharpen("))
        assertEquals(1, countOf(video, "vec4 lumaOnlySharpen("))
    }

    @Test
    fun `fallback shaders do not use the luma helper`() {
        assertEquals(0, countOf(imageFallback, "lumaOnlySharpen"))
        assertEquals(0, countOf(videoFallback, "lumaOnlySharpen"))
        assertEquals(0, countOf(imageFallback, "uChromaKeep"))
        assertEquals(0, countOf(videoFallback, "uChromaKeep"))
    }

    @Test
    fun `video shader has deblock and tonemap wired`() {
        // 去块：只在 8x8 块边界上做，且必须由代码调用一次。
        assertTrue(video.contains("uniform float uDeblock;"))
        assertTrue(video.contains("vec4 deblockColor("))
        assertEquals(2, countOf(video, "deblockColor("))
        assertTrue(video.contains("vec2(8.0)"))
        // tonemap：统一入口 + 4 处最终写入都要经过它。
        assertTrue(video.contains("uniform float uTonemapMode;"))
        assertTrue(video.contains("vec4 applyVideoTonemap("))
        assertEquals(5, countOf(video, "applyVideoTonemap("))
        // 图片 shader 不该有视频专用的去块/tonemap。
        assertEquals(0, countOf(image, "uDeblock"))
        assertEquals(0, countOf(image, "uTonemapMode"))
        // 回退 shader 也不能引用（它们没有这些 uniform）。
        assertEquals(0, countOf(videoFallback, "uDeblock"))
        assertEquals(0, countOf(videoFallback, "uTonemapMode"))
        assertEquals(0, countOf(videoFallback, "applyVideoTonemap"))
    }

    @Test
    fun `edge-directed and local-contrast are wired in both enhanced shaders`() {
        listOf("image" to image, "video" to video).forEach { (name, src) ->
            listOf("uEdgeDirected", "uLocalContrast").forEach { u ->
                val uniformAt = src.indexOf("uniform float $u;")
                assertTrue("$name: 缺少 $u", uniformAt >= 0)
                assertEquals("$name: $u 只声明一次", 1, countOf(src, "uniform float $u;"))
            }
            // uniform 必须先于使用它的函数
            assertTrue(
                "$name: uEdgeDirected 必须在助手之前声明",
                src.indexOf("uniform float uEdgeDirected;") < src.indexOf("vec4 edgeDirectedColor("),
            )
            assertTrue(
                "$name: uLocalContrast 必须在助手之前声明",
                src.indexOf("uniform float uLocalContrast;") < src.indexOf("vec4 localContrastColor("),
            )
            // 各调用一次（增强分支里）
            assertEquals("$name: edgeDirectedColor 调用次数", 2, countOf(src, "edgeDirectedColor("))
            assertEquals("$name: localContrastColor 调用次数", 2, countOf(src, "localContrastColor("))
        }
        // 回退 shader 不能引用
        listOf(imageFallback, videoFallback).forEach { src ->
            assertEquals(0, countOf(src, "edgeDirectedColor"))
            assertEquals(0, countOf(src, "localContrastColor"))
            assertEquals(0, countOf(src, "uEdgeDirected"))
            assertEquals(0, countOf(src, "uLocalContrast"))
        }
    }

    private fun countOf(source: String, needle: String): Int {
        var count = 0
        var index = source.indexOf(needle)
        while (index >= 0) {
            count++
            index = source.indexOf(needle, index + needle.length)
        }
        return count
    }
}
