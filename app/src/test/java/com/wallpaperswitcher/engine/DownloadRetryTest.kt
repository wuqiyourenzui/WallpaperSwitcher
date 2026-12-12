package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载重试的退避策略。
 *
 * 两套退避并存：
 *  - [OnlineFetcher.downloadBackoffMs]：普通失败（断流/超时），线性 0.5s×n；
 *  - [OnlineFetcher.throttleBackoffMs]：服务端"拒"（404/429/5xx），按连续次数翻倍，
 *    因为网盘网关限流是成段的（实测 122 张里失败序号是 14-25、38-49 这样的连续区间）。
 */
class DownloadRetryTest {

    @Test
    fun backoffGrowsLinearlyWithTheAttemptNumber() {
        assertEquals(500L, OnlineFetcher.downloadBackoffMs(1))
        assertEquals(1000L, OnlineFetcher.downloadBackoffMs(2))
        assertEquals(1500L, OnlineFetcher.downloadBackoffMs(3))
    }

    @Test
    fun backoffIsAlwaysPositiveEvenForNonsenseAttemptNumbers() {
        assertTrue(OnlineFetcher.downloadBackoffMs(0) > 0L)
        assertTrue(OnlineFetcher.downloadBackoffMs(-7) > 0L)
    }

    @Test
    fun throttleBackoffDoublesUntilItCaps() {
        assertEquals(1000L, OnlineFetcher.throttleBackoffMs(1))
        assertEquals(2000L, OnlineFetcher.throttleBackoffMs(2))
        assertEquals(4000L, OnlineFetcher.throttleBackoffMs(3))
        assertEquals(8000L, OnlineFetcher.throttleBackoffMs(4))
        // 封顶：再怎么被拒也不超过 8 秒，否则一张图能等到天荒地老。
        assertEquals(8000L, OnlineFetcher.throttleBackoffMs(9))
        // 非法输入按第一次处理，不能返回 0（否则等于没退避，直接撞限流墙）。
        assertEquals(1000L, OnlineFetcher.throttleBackoffMs(0))
        assertEquals(1000L, OnlineFetcher.throttleBackoffMs(-3))
    }

    @Test
    fun throttleBackoffIsLongerThanThePlainOneAfterTwoRejects() {
        assertTrue(OnlineFetcher.throttleBackoffMs(2) > OnlineFetcher.downloadBackoffMs(2))
    }
}
