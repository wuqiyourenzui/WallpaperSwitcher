package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "抓最大那张"的候选链。真机需求：订阅源给的是缩略图 URL，下到分组里的必须是
 * 能找到的最大版本；而**猜错不能丢图** —— 所以链尾永远是页面给的 URL。
 */
class OriginalImageUrlCandidatesTest {

    @Test
    fun `size word tries the original variants first`() {
        val chain = OriginalImageUrl.candidates("https://img.example.com/a/photo_small.jpg")
        // 顺序：先试"去掉尺寸后缀"（最常见就是原图），再试 _orig/_original/_large
        assertEquals(
            listOf(
                "https://img.example.com/a/photo.jpg",
                "https://img.example.com/a/photo_orig.jpg",
                "https://img.example.com/a/photo_original.jpg",
            ),
            chain.dropLast(1),
        )
        // 链尾兜底：页面给的 URL 一定在，且猜错不会丢图
        assertEquals("https://img.example.com/a/photo_small.jpg", chain.last())
    }

    @Test
    fun `thumbnail and thumb are treated as the same kind of variant`() {
        assertEquals(
            "https://x.test/p/cover.jpg",
            OriginalImageUrl.candidates("https://x.test/p/cover_thumbnail.jpg").first(),
        )
        assertEquals(
            "https://x.test/p/cover.jpg",
            OriginalImageUrl.candidates("https://x.test/p/cover-thumb.jpg").first(),
        )
    }

    @Test
    fun `large is upgraded to orig and not retried as large`() {
        val chain = OriginalImageUrl.candidates("https://x.test/p/hero_large.png")
        // 去掉后缀那张排第一，然后是 _orig / _original；`_large` 不再重复尝试。
        assertEquals("https://x.test/p/hero.png", chain[0])
        assertTrue(chain.contains("https://x.test/p/hero_orig.png"))
        assertEquals("https://x.test/p/hero_large.png", chain.last())
    }

    @Test
    fun `numeric tumblr suffix is dropped`() {
        assertEquals(
            "https://66.media.tumblr.com/abc/tumblr_xyz.jpg",
            OriginalImageUrl.candidates(
                "https://66.media.tumblr.com/abc/tumblr_xyz_500.jpg",
            ).first(),
        )
    }

    @Test
    fun `blogspot path segment maps to s0`() {
        assertEquals(
            "https://1.bp.blogspot.com/-abc/s0/full.jpg",
            OriginalImageUrl.candidates(
                "https://1.bp.blogspot.com/-abc/s320-c/full.jpg",
            ).first(),
        )
    }

    @Test
    fun `wordpress size suffix and resize params still upgrade`() {
        val chain = OriginalImageUrl.candidates("https://x.test/a/photo-300x200.jpg?w=300&sig=abc")
        assertTrue(chain.first().startsWith("https://x.test/a/photo.jpg"))
        assertTrue(chain.first().contains("sig=abc"))
    }

    @Test
    fun `plain url without variant hints is passed through`() {
        val url = "https://x.test/a/photo.jpg"
        assertEquals(listOf(url), OriginalImageUrl.candidates(url))
    }

    @Test
    fun `chain is short and never contains duplicates`() {
        val chain = OriginalImageUrl.candidates("https://x.test/p/cover_small.jpg")
        assertTrue("链太长: $chain", chain.size <= 4)
        assertEquals(chain.size, chain.distinct().size)
        assertTrue(chain.size >= 2)
    }
}
