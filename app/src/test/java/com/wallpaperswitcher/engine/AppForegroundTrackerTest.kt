package com.wallpaperswitcher.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * 无障碍通道的缓存必须**会过期**。
 *
 * 真机上出现过：前台已经是 `com.android.settings`，缓存还停在旧包名（事件包的
 * 污染 + 30 分钟 TTL），悬浮按钮于是按错误的结论显示/隐藏 —— 本应用自己的
 * 界面在上时也可能留着按钮。
 *
 * 现在包名只由服务里的 300ms 主动轮询写入，[AppForegroundTracker.FRESH_MS]
 * 一到就作废、退回 UsageStats；服务断开立刻清空。
 */
class AppForegroundTrackerTest {

    @Before
    fun setUp() {
        // 先断一次清掉上个用例留下的缓存。
        AppForegroundTracker.setServiceEnabled(false)
        AppForegroundTracker.setServiceEnabled(true)
    }

    @After
    fun tearDown() {
        AppForegroundTracker.setServiceEnabled(false)
    }

    @Test
    fun `fresh package is returned`() {
        AppForegroundTracker.onForegroundPackage("com.miui.home", nowMs = 1_000L)
        assertEquals("com.miui.home", AppForegroundTracker.foregroundPackage(nowMs = 1_100L))
        assertEquals(
            "com.miui.home",
            AppForegroundTracker.foregroundPackage(nowMs = 1_000L + AppForegroundTracker.FRESH_MS),
        )
    }

    @Test
    fun `stale package is dropped so the caller falls back`() {
        AppForegroundTracker.onForegroundPackage("com.miui.home", nowMs = 1_000L)
        assertNull(
            AppForegroundTracker.foregroundPackage(
                nowMs = 1_001L + AppForegroundTracker.FRESH_MS,
            ),
        )
    }

    @Test
    fun `disabled service never reports a cached package`() {
        AppForegroundTracker.onForegroundPackage("com.miui.home", nowMs = 1_000L)
        AppForegroundTracker.setServiceEnabled(false)
        assertNull(AppForegroundTracker.foregroundPackage(nowMs = 1_000L))
        assertEquals(Long.MAX_VALUE, AppForegroundTracker.ageMs(nowMs = 1_000L))
    }

    @Test
    fun `blank package does not overwrite the last good one`() {
        AppForegroundTracker.onForegroundPackage("com.miui.home", nowMs = 5_000L)
        AppForegroundTracker.onForegroundPackage("   ", nowMs = 5_100L)
        assertEquals("com.miui.home", AppForegroundTracker.foregroundPackage(nowMs = 5_100L))
        assertEquals(100L, AppForegroundTracker.ageMs(nowMs = 5_100L))
    }

    @Test
    fun `age is never before the first poll`() {
        assertEquals(Long.MAX_VALUE, AppForegroundTracker.ageMs(nowMs = 42L))
    }
}
