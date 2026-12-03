package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图片 API 的分类目录与端点生成。
 *
 * 钉住的是实测出来的 API 约束：一次只能要一个分类、分类顺序稳定（否则保存后
 * 生成的端点文本每次都变）、`?w=` 只给缩略图用、视频分类要能被识别。
 */
class ImageApiRulesTest {

    @Test
    fun `endpoints follow the category table order`() {
        val text = ImageApiRules.endpointsFor(
            "t.alcy.cc", setOf("moe", "mp", "pc"), perCategory = 4,
        )
        assertEquals(
            "https://t.alcy.cc/json?pc=4\n" +
                "https://t.alcy.cc/json?mp=4\n" +
                "https://t.alcy.cc/json?moe=4",
            text,
        )
    }

    @Test
    fun `every category gets its own single-category endpoint`() {
        // 实测 ?pc=1&mp=1 只返回第一条，?all=3 返回 HTML：必须一行一个分类。
        val text = ImageApiRules.endpointsFor("t.alcy.cc", setOf("pc", "acg"), perCategory = 2)
        assertEquals(
            "https://t.alcy.cc/json?pc=2\nhttps://t.alcy.cc/json?acg=2",
            text,
        )
    }

    @Test
    fun `count is clamped into a sane range`() {
        assertEquals("https://t.alcy.cc/json?mp=1", ImageApiRules.endpoint("t.alcy.cc", "mp", 0))
        assertEquals("https://t.alcy.cc/json?mp=20", ImageApiRules.endpoint("t.alcy.cc", "mp", 99))
    }

    @Test
    fun `selected categories can be read back from saved endpoints`() {
        val saved = "https://t.alcy.cc/json?pc=4\n# https://t.alcy.cc/json?acg=2\n" +
            "https://t.alcy.cc/json?moe=4\nhttps://example.com/feed.xml"
        assertEquals(setOf("pc", "moe"), ImageApiRules.selectedFrom(saved))
    }

    @Test
    fun `round trip keeps the same selection`() {
        val selected = setOf("mp", "ys", "tx")
        val text = ImageApiRules.endpointsFor("t.alcy.cc", selected)
        assertEquals(selected, ImageApiRules.selectedFrom(text))
    }

    @Test
    fun `thumbnail url appends a width parameter once`() {
        val url = "https://t.alcy.cc/pic/mp/87.webp"
        assertEquals("https://t.alcy.cc/pic/mp/87.webp?w=400", ImageApiRules.thumbnailUrl(url, 400))
        // 已经有参数时不重复叠加。
        assertEquals(
            "https://t.alcy.cc/pic/mp/87.webp?w=400",
            ImageApiRules.thumbnailUrl("https://t.alcy.cc/pic/mp/87.webp?w=400", 400),
        )
        assertTrue(ImageApiRules.thumbnailUrl("file:///x.webp").contains("file:///x.webp"))
    }

    @Test
    fun `video category links are detected`() {
        assertTrue(ImageApiRules.isVideoUrl("https://t.alcy.cc/pic/acg/916397.mp4"))
        assertTrue(ImageApiRules.isVideoUrl("https://t.alcy.cc/pic/acg/x.MP4"))
        assertFalse(ImageApiRules.isVideoUrl("https://t.alcy.cc/pic/mp/87.webp"))
        // 缩略图 URL（带 ?w=）不能因为参数被当成视频。
        assertFalse(ImageApiRules.isVideoUrl("https://t.alcy.cc/pic/mp/87.webp?w=400"))
    }

    @Test
    fun `acg is flagged as a video category`() {
        val acg = ImageApiRules.ALCY_CATEGORIES.first { it.key == "acg" }
        assertTrue(acg.video)
        assertTrue(ImageApiRules.ALCY_CATEGORIES.filter { !it.video }.size >= 13)
    }

    @Test
    fun `default selection is the three phone-friendly categories`() {
        assertEquals(setOf("mp", "pc", "moe"), ImageApiRules.ALCY_DEFAULT_SELECTED)
    }
}
