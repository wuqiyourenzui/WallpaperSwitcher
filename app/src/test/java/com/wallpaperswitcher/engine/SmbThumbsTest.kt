package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * SMB 缩略图缓存的纯策略。
 *
 * 这两条出错都会直接体现在界面上：缓存键撞了 → 两个目录的图互相顶掉；
 * 淘汰算错 → 正在看的缩略图被删、网格闪一下变占位。
 */
class SmbThumbsTest {

    @Test
    fun `cache key is stable and unique per source and path`() {
        val a = SmbThumbs.cacheKey(2L, "/包/01.jpg")
        val b = SmbThumbs.cacheKey(2L, "/包/01.jpg")
        val otherPath = SmbThumbs.cacheKey(2L, "/包/02.jpg")
        val otherSource = SmbThumbs.cacheKey(3L, "/包/01.jpg")
        assertEquals("同一源同一路径必须稳定", a, b)
        assertNotEquals("不同路径不能撞键", a, otherPath)
        assertNotEquals("不同源不能撞键", a, otherSource)
        assertEquals("SHA-1 hex 应为 40 位", 40, a.length)
    }

    @Test
    fun `excess count respects the file limit`() {
        assertEquals(0, SmbThumbs.excessCount(emptyList(), 10, 1000))
        assertEquals(0, SmbThumbs.excessCount(listOf(1L, 1L, 1L), 10, 1000))
        // 5 个文件，上限 3 → 删最久未用的 2 个
        assertEquals(2, SmbThumbs.excessCount(listOf(1L, 1L, 1L, 1L, 1L), 3, 1000))
    }

    @Test
    fun `excess count respects the byte limit`() {
        // 3 × 10B = 30B，上限 25B → 删最老的 1 个
        assertEquals(1, SmbThumbs.excessCount(listOf(10L, 10L, 10L), 100, 25))
        // 上限比单张还小 → 全删
        assertEquals(2, SmbThumbs.excessCount(listOf(10L, 10L), 100, 5))
        // 刚好卡在上限上：不删
        assertEquals(0, SmbThumbs.excessCount(listOf(10L, 10L), 100, 20))
    }
}
