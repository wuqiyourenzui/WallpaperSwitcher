package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.RssSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 订阅源的抓取限制：默认值 + 用户自定义（源上的三个字段，0 = 用默认）。
 *
 * 用户报的"api 的图片不断更新，没有限制"= 随机图接口没有翻页尽头。默认值之外，
 * 编辑页现在允许每个源自己定；这里钉住"填 0 / 填越界 = 回到默认"和"保留条数
 * 不能小于一轮抓取量"。
 */
class RssImageApiLimitTest {

    private fun image(
        now: Long,
        maxPerFetch: Int = 0,
        keepCount: Int = 0,
        cooldownMinutes: Int = 0,
    ) = RssSource(
        id = 1,
        type = RssSource.TYPE_IMAGE_API,
        lastFetchAt = now,
        maxPerFetch = maxPerFetch,
        keepCount = keepCount,
        refreshCooldownMinutes = cooldownMinutes,
    )

    @Test
    fun `defaults apply when the source says nothing`() {
        val src = image(0L)
        assertEquals(RssSync.IMAGE_API_MAX_PER_FETCH, RssSync.perFetchCap(src))
        assertEquals(RssSync.IMAGE_API_KEEP_PER_SOURCE, RssSync.keepCount(src))
        assertNull(RssSync.perFetchCap(RssSource(id = 2, type = RssSource.TYPE_FEED)))
    }

    @Test
    fun `custom values override the defaults`() {
        val src = image(0L, maxPerFetch = 12, keepCount = 100, cooldownMinutes = 30)
        assertEquals(12, RssSync.perFetchCap(src))
        assertEquals(100, RssSync.keepCount(src))
        assertEquals(30 * 60_000L, ImageApiRules.cooldownMs(src.refreshCooldownMinutes, Long.MAX_VALUE))
    }

    @Test
    fun `feed sources can be limited too`() {
        val feed = RssSource(id = 3, type = RssSource.TYPE_FEED, maxPerFetch = 5, keepCount = 50)
        assertEquals(5, RssSync.perFetchCap(feed))
        assertEquals(50, RssSync.keepCount(feed))
    }

    @Test
    fun `out of range customs fall back to the default`() {
        assertEquals(
            RssSync.IMAGE_API_MAX_PER_FETCH,
            ImageApiRules.maxPerFetch(-5, RssSync.IMAGE_API_MAX_PER_FETCH),
        )
        assertEquals(0L + 3_600_000L, ImageApiRules.cooldownMs(60, 0L))
        assertEquals(
            RssSync.IMAGE_API_MIN_REFRESH_INTERVAL_MS,
            ImageApiRules.cooldownMs(0, RssSync.IMAGE_API_MIN_REFRESH_INTERVAL_MS),
        )
    }

    @Test
    fun `keep count is never smaller than one fetch`() {
        // 保留 10 条、每轮 32 条 = 刚进来的图立刻被 prune 掉，必须抬到一轮的量。
        assertEquals(32, ImageApiRules.keepCount(10, perFetch = 32, defaultKeep = 64))
        assertEquals(64, ImageApiRules.keepCount(0, perFetch = 32, defaultKeep = 64))
    }

    @Test
    fun `cooldown controls the auto refresh`() {
        val fetchedAt = 10_000_000L
        // 默认 10 分钟：9 分钟时不允许，11 分钟时允许。
        assertFalse(RssSync.canAutoRefresh(image(fetchedAt), fetchedAt + 9 * 60_000L))
        assertTrue(RssSync.canAutoRefresh(image(fetchedAt), fetchedAt + 11 * 60_000L))
        // 自定义 1 分钟：2 分钟后就能再刷。
        val custom = image(fetchedAt, cooldownMinutes = 1)
        assertTrue(RssSync.canAutoRefresh(custom, fetchedAt + 2 * 60_000L))
    }

    @Test
    fun `feed cooldown stays zero so entering the list always refreshes`() {
        val feed = RssSource(id = 4, type = RssSource.TYPE_FEED, lastFetchAt = 500L)
        assertTrue(RssSync.canAutoRefresh(feed, nowMs = 501L))
    }

    @Test
    fun `first fetch is always allowed`() {
        assertTrue(RssSync.canAutoRefresh(image(0L), nowMs = 1_000L))
    }
}
